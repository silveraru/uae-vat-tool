#!/usr/bin/env bash
# Runs the public demo on one small AWS EC2 server, from this Mac. Needs Docker Desktop running and the
# AWS CLI signed in to the account to use, as its own profile: aws login --profile uaevat-demo
#   deploy/aws.sh up              create the server and start the demo on https://<ip>.sslip.io
#   deploy/aws.sh update          deploy the current commit to it, keeping the data
#   deploy/aws.sh ssh [command]   open a shell on the server, or run one command there
#   deploy/aws.sh down            delete the server and everything this script made
# The app's two images are built on this Mac, so the small server never has to build anything. They come
# from the current commit, which must be pushed: the server takes the compose file and the Keycloak realm
# from GitHub at that same commit. What the script made in AWS is listed in deploy/.aws-state.
set -euo pipefail
cd "$(dirname "$0")"

PROFILE="${AWS_PROFILE:-uaevat-demo}"
# The profile's own region, which aws login sets. On AWS's Free plan that's the project's region. AWS_REGION overrides it.
REGION="${AWS_REGION:-$(command aws configure get region --profile "$PROFILE" 2>/dev/null || true)}"
NAME="uaevat-demo"
STATE="$(pwd)/.aws-state"
KEY_FILE="$HOME/.ssh/$NAME.pem"
KNOWN_HOSTS="$HOME/.ssh/$NAME.known_hosts"
REPO_URL="$(git remote get-url origin)"
BRANCH="${BRANCH:-$(git rev-parse --abbrev-ref HEAD)}"
COMPOSE="sudo docker compose -f uae-vat-tool/deploy/docker-compose.yml"

aws() { command aws --profile "$PROFILE" --region "$REGION" --output text "$@"; }
save() { echo "$1=$2" >> "$STATE"; }
# A server made earlier keeps the account (profile) and region it was made in.
# shellcheck source=/dev/null
[ -f "$STATE" ] && . "$STATE"

SSH_OPTS=(-i "$KEY_FILE" -o "UserKnownHostsFile=$KNOWN_HOSTS" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10)
ssh_server() { ssh "${SSH_OPTS[@]}" "ubuntu@$IP" "$@"; }

# SSH is open only to this Mac's current public address. Let a new address in when it changes.
allow_my_ip() {
  local me
  me="$(curl -fsS https://checkip.amazonaws.com | tr -d '[:space:]')"
  aws ec2 authorize-security-group-ingress --group-id "$SG_ID" \
    --protocol tcp --port 22 --cidr "$me/32" >/dev/null 2>&1 || true
}

need_server() {
  if [ -z "${INSTANCE_ID:-}" ] || [ -z "${IP:-}" ]; then
    echo "No server yet. Run deploy/aws.sh up first." >&2
    exit 1
  fi
}

deploy() {
  local site="https://${IP//./-}.sslip.io" sha
  sha="$(git rev-parse HEAD)"
  git fetch -q origin "$BRANCH"
  if ! git merge-base --is-ancestor "$sha" "origin/$BRANCH"; then
    echo "Commit ${sha:0:7} isn't on GitHub yet. Push it (git push), then run this again." >&2
    exit 1
  fi
  if [ -n "$(git status --porcelain)" ]; then
    echo "Uncommitted changes are left out. This deploys commit ${sha:0:7}."
  fi
  if ! docker info >/dev/null 2>&1; then
    echo "Docker isn't running. Start Docker Desktop, then run this again." >&2
    exit 1
  fi

  # Built from a copy of exactly that commit: the whole repository, wherever this script is run from.
  echo "Building the images on this Mac from commit ${sha:0:7}"
  local src
  src="$(mktemp -d)"
  git -C "$(git rev-parse --show-toplevel)" archive "$sha" | tar -x -C "$src"
  docker build -q --platform "linux/$ARCH" -f "$src/deploy/backend.Dockerfile" \
    -t uaevat-aws-backend "$src" >/dev/null
  docker build -q --platform "linux/$ARCH" -f "$src/deploy/web.Dockerfile" \
    --build-arg SITE_URL="$site" -t uaevat-aws-web "$src" >/dev/null
  rm -rf "$src"

  echo "Sending them to the server. This takes a few minutes."
  ssh_server 'command -v docker >/dev/null || curl -fsSL https://get.docker.com | sudo sh >/dev/null'
  docker save uaevat-aws-backend uaevat-aws-web | gzip | ssh_server 'set -e
    gunzip | sudo docker load -q >/dev/null
    sudo docker tag uaevat-aws-backend uaevat-demo-backend
    sudo docker tag uaevat-aws-web uaevat-demo-web'

  ssh_server "set -e
    if [ ! -d uae-vat-tool ]; then git clone -q '$REPO_URL' uae-vat-tool; fi
    cd uae-vat-tool && git fetch -q origin '$BRANCH' && git checkout -q --detach '$sha'
    NO_BUILD=1 deploy/setup.sh '$site'
    sudo docker image prune -f >/dev/null"

  echo "Waiting for the backend"
  if ! ssh_server "until $COMPOSE logs backend 2>/dev/null | grep -q 'Started VatToolApplication'; do
        if $COMPOSE logs backend 2>/dev/null | grep -q 'APPLICATION FAILED TO START'; then exit 1; fi
        sleep 5
      done
      if $COMPOSE logs backend 2>/dev/null | grep -q 'Building the demo year'; then
        echo 'Building the demo year. This takes a few minutes.'
        until $COMPOSE logs backend 2>/dev/null | grep -q 'Demo year ready'; do sleep 5; done
      fi"; then
    echo "The backend failed to start. See: deploy/aws.sh ssh '$COMPOSE logs backend'" >&2
    exit 1
  fi
  echo
  echo "Live at $site"
  echo "Sign in as preparer, reviewer, partner, approver, auditor or admin (password demo-pass-1)."
}

up() {
  if [ -z "$REGION" ]; then
    echo "Profile $PROFILE has no region. Set one: aws configure set region <region> --profile $PROFILE" >&2
    exit 1
  fi
  local account
  account="$(aws sts get-caller-identity --query Account)" || {
    echo "The AWS CLI isn't signed in for profile $PROFILE. Run: aws login --profile $PROFILE" >&2
    exit 1
  }
  aws ec2 describe-availability-zones >/dev/null || {
    echo "Can't use $REGION. Check that the region is enabled for your account." >&2
    exit 1
  }
  echo "Using AWS account $account (profile $PROFILE) in $REGION"
  if [ ! -f "$STATE" ]; then
    save PROFILE "$PROFILE"
    save REGION "$REGION"
  fi

  if [ -z "${KEY_NAME:-}" ]; then
    echo "Creating SSH key $KEY_FILE"
    mkdir -p "$HOME/.ssh"
    (umask 077; aws ec2 create-key-pair --key-name "$NAME" --key-type ed25519 --query KeyMaterial > "$KEY_FILE")
    KEY_NAME="$NAME"
    save KEY_NAME "$KEY_NAME"
  fi

  if [ -z "${SG_ID:-}" ]; then
    echo "Creating the firewall (security group)"
    local vpc
    vpc="$(aws ec2 describe-vpcs --filters Name=is-default,Values=true --query 'Vpcs[0].VpcId')"
    if [ "$vpc" = "None" ]; then
      echo "This region has no default VPC. Create one in the VPC console (Actions, Create default VPC)." >&2
      exit 1
    fi
    SG_ID="$(aws ec2 create-security-group --group-name "$NAME" --vpc-id "$vpc" \
      --description "UAE VAT tool public demo: web open, SSH from the owner only" --query GroupId)"
    save SG_ID "$SG_ID"
    aws ec2 authorize-security-group-ingress --group-id "$SG_ID" --ip-permissions \
      'IpProtocol=tcp,FromPort=80,ToPort=80,IpRanges=[{CidrIp=0.0.0.0/0}]' \
      'IpProtocol=tcp,FromPort=443,ToPort=443,IpRanges=[{CidrIp=0.0.0.0/0}]' \
      'IpProtocol=udp,FromPort=443,ToPort=443,IpRanges=[{CidrIp=0.0.0.0/0}]' >/dev/null
  fi
  allow_my_ip

  if [ -z "${INSTANCE_ID:-}" ]; then
    # t4g.small (2 Arm vCPUs, 2 GB) is on the Free Tier list. INSTANCE_TYPE picks another, such as
    # c7i-flex.large for 4 GB.
    local type="${INSTANCE_TYPE:-t4g.small}"
    if [ "$(aws ec2 describe-instance-type-offerings --filters "Name=instance-type,Values=$type" \
          --query 'length(InstanceTypeOfferings)')" = "0" ]; then
      echo "$REGION doesn't offer $type. Using t3.small."
      type="t3.small"
    fi
    ARCH="$(aws ec2 describe-instance-types --instance-types "$type" \
      --query 'InstanceTypes[0].ProcessorInfo.SupportedArchitectures[0]')"
    if [ "$ARCH" = "x86_64" ]; then ARCH="amd64"; fi
    save ARCH "$ARCH"
    local ami
    ami="$(aws ssm get-parameter --query Parameter.Value \
      --name "/aws/service/canonical/ubuntu/server/24.04/stable/current/$ARCH/hvm/ebs-gp3/ami-id")"
    echo "Starting a $type server (Ubuntu 24.04)"
    # Swap, so memory nobody is using moves to disk and a busy moment doesn't stop a container.
    local user_data='#!/bin/bash
fallocate -l 4G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo "/swapfile none swap sw 0 0" >> /etc/fstab'
    INSTANCE_ID="$(aws ec2 run-instances --image-id "$ami" --instance-type "$type" \
      --key-name "$KEY_NAME" --security-group-ids "$SG_ID" \
      --block-device-mappings 'DeviceName=/dev/sda1,Ebs={VolumeSize=20,VolumeType=gp3,Encrypted=true,DeleteOnTermination=true}' \
      --metadata-options HttpTokens=required,HttpEndpoint=enabled \
      --credit-specification CpuCredits=standard \
      --user-data "$user_data" \
      --tag-specifications "ResourceType=instance,Tags=[{Key=Name,Value=$NAME}]" \
                           "ResourceType=volume,Tags=[{Key=Name,Value=$NAME}]" \
      --query 'Instances[0].InstanceId')"
    save INSTANCE_ID "$INSTANCE_ID"
    aws ec2 wait instance-running --instance-ids "$INSTANCE_ID"
  fi

  if [ -z "${ALLOC_ID:-}" ]; then
    echo "Giving it a fixed public address (Elastic IP)"
    ALLOC_ID="$(aws ec2 allocate-address --domain vpc \
      --tag-specifications "ResourceType=elastic-ip,Tags=[{Key=Name,Value=$NAME}]" --query AllocationId)"
    save ALLOC_ID "$ALLOC_ID"
    aws ec2 associate-address --allocation-id "$ALLOC_ID" --instance-id "$INSTANCE_ID" >/dev/null
    IP="$(aws ec2 describe-addresses --allocation-ids "$ALLOC_ID" --query 'Addresses[0].PublicIp')"
    save IP "$IP"
  fi

  echo "Waiting for $IP to accept SSH"
  for _ in $(seq 60); do
    ssh_server true 2>/dev/null && break
    sleep 5
  done
  ssh_server 'cloud-init status --wait >/dev/null'
  deploy
}

down() {
  [ -f "$STATE" ] || { echo "Nothing to delete: deploy/.aws-state doesn't exist."; exit 0; }
  echo "This deletes the demo server in $REGION and all its data:"
  cat "$STATE"
  read -r -p "Type delete to go ahead: " answer
  [ "$answer" = "delete" ] || { echo "Left as it is."; exit 1; }
  if [ -n "${INSTANCE_ID:-}" ]; then
    aws ec2 terminate-instances --instance-ids "$INSTANCE_ID" >/dev/null
    echo "Waiting for the server to be gone"
    aws ec2 wait instance-terminated --instance-ids "$INSTANCE_ID"
  fi
  if [ -n "${ALLOC_ID:-}" ]; then aws ec2 release-address --allocation-id "$ALLOC_ID"; fi
  if [ -n "${SG_ID:-}" ]; then aws ec2 delete-security-group --group-id "$SG_ID"; fi
  if [ -n "${KEY_NAME:-}" ]; then
    aws ec2 delete-key-pair --key-name "$KEY_NAME" >/dev/null
    rm -f "$KEY_FILE" "$KNOWN_HOSTS"
  fi
  docker image rm uaevat-aws-backend uaevat-aws-web >/dev/null 2>&1 || true
  rm -f "$STATE"
  echo "Deleted. Nothing from this script is left in AWS."
}

case "${1:-}" in
  up) up ;;
  update) need_server; allow_my_ip; deploy ;;
  ssh) need_server; allow_my_ip; shift; ssh -t "${SSH_OPTS[@]}" "ubuntu@$IP" "$@" ;;
  down) down ;;
  *) echo "Usage: deploy/aws.sh up | update | ssh [command] | down" >&2; exit 1 ;;
esac
