#!/bin/bash
# First boot of the demonstration host (Ubuntu 24.04 ARM64). Holds no secret. provision.py fills in the marker below.
# The deadline guard comes first; any failure powers the instance off, which terminates it.
set -euo pipefail
shutdown -P +108 "marketplace deadline"
trap 'shutdown -P now' ERR

install -d -m 0755 /opt/marketplace /var/lib/marketplace
cat >/opt/marketplace/deadline.py <<'GUARD'
@@DEADLINE_PY@@
GUARD
cat >/etc/systemd/system/marketplace-deadline.service <<'UNIT'
[Unit]
Description=Power off at the demonstration deadline

[Service]
Type=oneshot
ExecStart=/usr/bin/python3 /opt/marketplace/deadline.py
UNIT
cat >/etc/systemd/system/marketplace-deadline.timer <<'UNIT'
[Unit]
Description=Check the demonstration deadline every minute

[Timer]
OnBootSec=30s
OnUnitActiveSec=1min
OnActiveSec=1s
AccuracySec=5s

[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now marketplace-deadline.timer
systemctl start marketplace-deadline.service
test -s /var/lib/marketplace/deadline.json

# containers never reach instance metadata, in addition to hop limit 1; reapplied whenever Docker restarts
cat >/etc/systemd/system/marketplace-imds-block.service <<'UNIT'
[Unit]
Description=Block instance metadata from containers
Requires=docker.service
After=docker.service
PartOf=docker.service

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/bin/sh -c 'iptables -C DOCKER-USER -d 169.254.169.254/32 -j DROP 2>/dev/null || iptables -I DOCKER-USER -d 169.254.169.254/32 -j DROP'

[Install]
WantedBy=docker.service
UNIT

export DEBIAN_FRONTEND=noninteractive
snapshot=20261229T000000Z
apt-get -o DPkg::Lock::Timeout=300 update --snapshot "$snapshot" -o APT::Update::Error-Mode=any
apt-get -o DPkg::Lock::Timeout=300 install --snapshot "$snapshot" -y --no-install-recommends docker.io docker-compose-v2 git
snap wait system seed.loaded
snap install aws-cli --classic
systemctl daemon-reload
systemctl enable --now docker.service marketplace-imds-block.service
touch /var/lib/marketplace/bootstrap-complete
