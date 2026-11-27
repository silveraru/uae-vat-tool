#!/usr/bin/env bash
# Runs the public demo on one AWS EC2 server, from this Mac. Needs the AWS CLI, signed in (aws login).
#   deploy/aws.sh up       create the server and start the demo on https://<ip>.sslip.io
#   deploy/aws.sh update   pull the latest pushed code on the server and rebuild, keeping the data
#   deploy/aws.sh ssh      open a shell on the server
#   deploy/aws.sh down     delete the server and everything this script made, which stops the charges
# The server clones the code from GitHub, so push first. What it made is listed in deploy/.aws-state.
set -euo pipefail
cd "$(dirname "$0")"

REGION="${AWS_REGION:-me-central-1}"
NAME="uaevat-demo"
STATE="$(pwd)/.aws-state"
KEY_FILE="$HOME/.ssh/$NAME.pem"
KNOWN_HOSTS="$HOME/.ssh/$NAME.known_hosts"
REPO_URL="$(git remote get-url origin)"
BRANCH="${BRANCH:-$(git rev-parse --abbrev-ref HEAD)}"

aws() { command aws --region "$REGION" --output text "$@"; }
save() { echo "$1=$2" >> "$STATE"; }
[ -f "$STATE" ] && . "$STATE"

ssh_opts() {
  echo -i "$KEY_FILE" -o UserKnownHostsFile="$KNOWN_HOSTS" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10
}
ssh_server() { ssh $(ssh_opts) "ubuntu@$IP" "$@"; }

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

# Clones or updates the code on the server, then runs setup.sh, which builds and starts everything.
deploy() {
  local site="https://${IP//./-}.sslip.io"
  ssh_server "set -e
    if [ ! -d uae-vat-tool ]; then git clone -q -b '$BRANCH' '$REPO_URL' uae-vat-tool; fi
    cd uae-vat-tool && git fetch -q origin '$BRANCH' && git checkout -q '$BRANCH' && git merge -q --ff-only 'origin/$BRANCH'
    deploy/setup.sh '$site'"
  echo
  echo "The demo will be at $site once the backend logs 'Demo year ready'."
  echo "Follow it with:  deploy/aws.sh ssh 'sudo docker compose -f uae-vat-tool/deploy/docker-compose.yml logs -f backend'"
}

up() {
  aws ec2 describe-availability-zones >/dev/null || {
    echo "Can't use $REGION. Check that you're signed in (aws login) and that the region is enabled for your account." >&2
    exit 1
  }

  if [ -z "${KEY_NAME:-}" ]; then
    echo "Creating SSH key $KEY_FILE"
    mkdir -p "$HOME/.ssh"
    (umask 077; aws ec2 create-key-pair --key-name "$NAME" --key-type ed25519 --query KeyMaterial > "$KEY_FILE")
    save KEY_NAME "$NAME"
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
    # Graviton (Arm) where the region has it: cheaper, and the same architecture the demo was tested on (Apple Silicon).
    local type="t4g.medium" arch="arm64"
    if [ "$(aws ec2 describe-instance-type-offerings --filters Name=instance-type,Values=$type \
          --query 'length(InstanceTypeOfferings)')" = "0" ]; then
      type="t3.medium" arch="amd64"
    fi
    local ami
    ami="$(aws ssm get-parameter --query Parameter.Value \
      --name "/aws/service/canonical/ubuntu/server/24.04/stable/current/$arch/hvm/ebs-gp3/ami-id")"
    echo "Starting a $type server (Ubuntu 24.04)"
    # 4 GB of memory is enough to run the demo, but building it on the server needs a little more.
    local user_data='#!/bin/bash
fallocate -l 4G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo "/swapfile none swap sw 0 0" >> /etc/fstab'
    INSTANCE_ID="$(aws ec2 run-instances --image-id "$ami" --instance-type "$type" \
      --key-name "$KEY_NAME" --security-group-ids "$SG_ID" \
      --block-device-mappings 'DeviceName=/dev/sda1,Ebs={VolumeSize=30,VolumeType=gp3,DeleteOnTermination=true}' \
      --metadata-options HttpTokens=required,HttpEndpoint=enabled \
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
  [ -n "${ALLOC_ID:-}" ] && aws ec2 release-address --allocation-id "$ALLOC_ID"
  [ -n "${SG_ID:-}" ] && aws ec2 delete-security-group --group-id "$SG_ID"
  if [ -n "${KEY_NAME:-}" ]; then
    aws ec2 delete-key-pair --key-name "$KEY_NAME" >/dev/null
    rm -f "$KEY_FILE" "$KNOWN_HOSTS"
  fi
  rm -f "$STATE"
  echo "Deleted. Nothing from this script is left in AWS."
}

case "${1:-}" in
  up) up ;;
  update) need_server; allow_my_ip; deploy ;;
  ssh) need_server; allow_my_ip; shift; ssh -t $(ssh_opts) "ubuntu@$IP" "$@" ;;
  down) down ;;
  *) echo "Usage: deploy/aws.sh up | update | ssh [command] | down" >&2; exit 1 ;;
esac
