# Public demo site

Runs the whole tool, with the demo year, so people can try it in a browser. One address serves
everything: the app, its API under `/api` and the sign-in pages from Keycloak. There are two ways:

- **On your Mac**, through Tailscale Funnel. Free and quick, but the site is only up while the Mac is
  on, awake and online. See [On your Mac](#on-your-mac-free).
- **On AWS**, one small EC2 server that `deploy/aws.sh` creates and sets up from your Mac. Always on,
  and it fits AWS's Free plan. See [On AWS](#on-aws).
- **On a server** that is always on, such as a free Oracle Cloud machine. Caddy gets the HTTPS
  certificate itself. See [1. Create the server](#1-create-the-server-about-15-minutes).

What is different from local development (`docker-compose.yml` at the root):

- The backend runs with the `public` profile (`application-public.yml`). The outbound URL guard stays
  on, and only the demo stub at `http://localhost:18097` is let through. Uploads are capped at 20 MB.
  Kafka and tracing are off.
- Only ports 80 and 443 are open. Postgres, MinIO, Keycloak's admin console, mailpit and the metrics
  port can't be reached from outside. Keycloak's account pages are blocked too, so a visitor can't
  change a shared demo user's password.
- Every secret is random, written once to `deploy/.env` on the server. That file is git-ignored.
- On a server, every night at 03:00 Dubai time, `reset.sh` wipes the data and builds a fresh demo
  year, so what one visitor changes is gone the next day. The site is down for a few minutes while
  that runs. On a Mac, run `deploy/mac.sh reset` yourself when you want a fresh start.

Visitors sign in as `preparer`, `reviewer`, `partner`, `approver`, `auditor` or `admin`. The password for
all of them is `demo-pass-1`. Everyone signed in as the same user shares that user's view.

## On your Mac (free)

[Tailscale Funnel](https://tailscale.com/kb/1223/funnel) gives the Mac a fixed public address,
`https://<mac name>.<tailnet>.ts.net`, and holds the HTTPS certificate. The site listens only on
`127.0.0.1:18300`, so nothing else on your local network can see it. Tailscale's free plan is for
non-commercial use.

1. **Install Tailscale.** Download the Mac app from <https://tailscale.com/download/mac>, open it,
   and sign in from the menu bar icon. Google, Microsoft or GitHub accounts all work.
2. **Optional: rename the Mac.** The site's address uses the Mac's name. To get a nicer one, open
   <https://login.tailscale.com/admin/machines>, click **…** next to this Mac, then
   **Edit machine name**, for example `uaevat-demo`.
3. **Start Docker Desktop.**
4. **Start the site.** In Terminal:

   ```bash
   cd ~/uae-vat-tool
   deploy/mac.sh
   ```

   The first run takes several minutes to build. The first time, Tailscale prints a link to turn on
   Funnel and HTTPS for your tailnet. Open it, approve, and the script carries on. It ends by printing
   the address and keeping the Mac awake.
5. **Keep it up.** Leave that Terminal window open, the Mac plugged in and the lid open. Ctrl+C lets
   the Mac sleep again, and the site stops answering while it sleeps. Run `deploy/mac.sh` again to
   keep it awake. That's quick after the first time.

| To | Run |
| --- | --- |
| Take it off the internet | `deploy/mac.sh stop` |
| Start from a fresh demo year | `deploy/mac.sh reset` |
| Pick up code changes | `deploy/mac.sh` again |

It runs alongside the development stack without clashing, but both together use most of the 8 GB
Docker Desktop has.

## On AWS

`deploy/aws.sh` makes one small EC2 server in your AWS profile's region and starts the demo on it:

- a `t4g.small`, with 2 Arm vCPUs and 2 GB of memory, which is on AWS's Free Tier list;
- a 20 GB encrypted disk, 4 GB of swap and a fixed public IP;
- a firewall that opens ports 80 and 443 to everyone, and SSH only to your Mac's current address.

The address is `https://<ip with dashes>.sslip.io`. It always resolves to that IP, so no DNS sign-up
is needed.

2 GB is tight for this app, so the server builds nothing. The script builds the backend and web
images on your Mac from the current commit and sends them over SSH. The server takes the compose file
and the Keycloak realm from GitHub at that same commit, so push before you deploy. On a machine with
less than 3 GB, `setup.sh` also writes smaller memory settings to `deploy/.env`: the Java heaps, a
MinIO limit, Postgres's buffers and fewer idle database connections. With those settings the demo
used about 1.5 GB in a local test, both while building the demo year and during the demo-tour test.

**Cost.** The server runs on standard CPU credits, so AWS never bills extra CPU time; if it's busy
for hours, it slows down instead. On AWS's Free plan nothing is charged: the server, disk and IP come
out of your credits, about $21 a month in Sydney ($15.48 for the server, $1.92 for the disk and $3.65
for the IP), so $100 lasts about four and a half months. When the credits or the plan's six months
run out, AWS closes the account and the site stops. On an ordinary paid account, the same costs go to
your card until `deploy/aws.sh down`.

Once:

1. `brew install awscli`
2. `aws login --profile uaevat-demo`, then sign in to the AWS account the demo should run in. The
   script always uses this profile, so an account the CLI uses by default is never touched. Set
   `AWS_PROFILE` to use another profile.

   On AWS's Free plan, a project can only use the one region AWS gave it, chosen from the country in
   your contact address: Sydney for India, Stockholm for the UAE. If sign-in says the region isn't
   supported for your project, run it again with that region, for example
   `aws login --profile uaevat-demo --region ap-southeast-2`.

Then, with Docker Desktop running:

```bash
git push
deploy/aws.sh up
```

It first prints the account it's about to use. The first run takes about 15 minutes: building on the
Mac, sending the images, installing Docker on the server and building the demo year. It ends with
the address once the demo is ready.

| To | Run |
| --- | --- |
| Deploy the current commit (push it first) | `deploy/aws.sh update` |
| Open a shell on the server | `deploy/aws.sh ssh` |
| Follow the backend's log | `deploy/aws.sh ssh 'sudo docker compose -f uae-vat-tool/deploy/docker-compose.yml logs -f backend'` |
| Delete it all | `deploy/aws.sh down` |

What the script made is listed in `deploy/.aws-state` (git-ignored), with the profile and region it
used. The SSH key is `~/.ssh/uaevat-demo.pem`. If your Mac's IP address changes, `update` and `ssh`
let the new one in. Before the first `up`, `AWS_REGION` overrides the profile's region, and
`INSTANCE_TYPE` picks a bigger server, such as `c7i-flex.large` for 4 GB.

## 1. Create the server (about 15 minutes)

This and the next two sections are for an always-on server, not the Mac.


1. Sign up at <https://www.oracle.com/cloud/free/>. Oracle asks for a card to check identity, but
   Always Free resources aren't charged. The **home region** you pick is permanent. Choose one near
   your visitors, such as Dubai or Abu Dhabi for the UAE (Jeddah, Mumbai or Frankfurt are alternatives).
2. Go to **Compute → Instances → Create instance**:
   - **Image**: Canonical Ubuntu 24.04.
   - **Shape**: Ampere, `VM.Standard.A1.Flex`, 4 OCPUs and 24 GB memory. That's the whole free allowance.
   - **SSH keys**: download the generated private key, or paste your own public key.
   - Leave networking as it is, so the server gets a public IPv4 address.

   If it says *Out of capacity*, try another availability domain, or try again later. Free Arm
   capacity comes and goes.
3. Open the web ports in the cloud firewall. On the instance page, open the subnet, then its
   **Security list**, then **Add ingress rules**. Add source `0.0.0.0/0`, TCP, destination port `80`,
   and the same again for `443`.
4. Optional but recommended: **Upgrade to Pay As You Go** in billing. Oracle may reclaim an
   Always Free server that sits mostly idle for a week, and paid accounts are exempt. Usage within
   the free limits still costs nothing. Set a budget alert of $1 as a safety net.

## 2. Give it a name (5 minutes)

Let's Encrypt needs a host name, not a bare IP address. A free one:

1. Sign in at <https://www.duckdns.org>, pick a subdomain (for example `uaevat-demo`), and set its
   IP to the server's public IP.
2. Check from your Mac: `ping uaevat-demo.duckdns.org` should show the server's IP.

If you own a domain, an `A` record pointing at the server works the same way.

## 3. Start it (20 to 30 minutes, mostly waiting)

```bash
ssh -i <your key> ubuntu@<server ip>
git clone https://github.com/silveraru/uae-vat-tool.git
cd uae-vat-tool
deploy/setup.sh https://uaevat-demo.duckdns.org
```

`setup.sh` installs Docker, opens ports 80 and 443 in the server's own firewall (Oracle's Ubuntu image
blocks them by default), writes `deploy/.env`, builds the images, starts everything and schedules the
nightly reset. On first start the backend builds the demo year, which takes a few minutes. Watch it with:

```bash
sudo docker compose -f deploy/docker-compose.yml logs -f backend
```

It's ready when the log says `Demo year ready`.

## Updating

Push to GitHub from your Mac, then on the server:

```bash
cd uae-vat-tool && git pull && deploy/setup.sh
```

This rebuilds and restarts and keeps the data. If the new code adds a database migration, it runs
on start. Run `deploy/reset.sh` too if you want a fresh demo year straight away.

## When something is wrong

| Symptom | Likely cause |
| --- | --- |
| The browser can't connect at all | Port 80 or 443 isn't open in the security list (step 1.3), or DuckDNS points at the wrong IP. |
| Certificate error | Caddy couldn't get a certificate, usually for the same reasons. `sudo docker compose -f deploy/docker-compose.yml logs web` says why. |
| Sign-in page shows "Invalid redirect uri" | The site is being opened on a different address than the one passed to `setup.sh`. |
| The app loads but every page says it can't reach the server | The backend is still building the demo year, or failed to start. Check its logs. |

To stop the site: `sudo docker compose -f deploy/docker-compose.yml down`. Add `-v` to delete the
data and the certificate as well.
