#!/usr/bin/env bash
# MiniPaaS: make network-online.target come up quickly when offline, so Docker (and the
# local registry container) don't wait ~2 min at boot without a network.
# Override for systemd-networkd-wait-online: --any --timeout=10, exit code ignored.
# Run with: sudo bash ~/minipaas/scripts/fast-network-online.sh
# Log: /tmp/minipaas-fast-network-online.log      Rollback: see ~/SETUP.md
set -euo pipefail
exec > >(tee /tmp/minipaas-fast-network-online.log) 2>&1

DIR=/etc/systemd/system/systemd-networkd-wait-online.service.d
DROPIN=$DIR/10-minipaas-fast-offline.conf
[ -e "$DROPIN" ] && { echo "ABORT: $DROPIN already exists"; exit 1; }

echo "== [1/3] write drop-in $DROPIN"
mkdir -p "$DIR"
cat > "$DROPIN" <<'EOF'
# MiniPaaS: reach network-online.target within 10 s even with no network.
#  --any        : online as soon as ONE required link (enp2s0 or a future wl*) is up
#                 (minipaas0 has RequiredForOnline=no, so it never counts)
#  --timeout=10 : give up after 10 s instead of the default 120 s
#  leading '-'  : a timeout (exit 1) doesn't mark the unit failed; see journalctl
[Service]
ExecStart=
ExecStart=-/usr/lib/systemd/systemd-networkd-wait-online --any --timeout=10
EOF
cat "$DROPIN"

echo "== [2/3] systemctl daemon-reload"
systemctl daemon-reload

echo "== [3/3] verify"
systemctl show systemd-networkd-wait-online -p ExecStart --no-pager
systemctl cat systemd-networkd-wait-online | grep -q 10-minipaas-fast-offline && echo "OK: drop-in loaded"
echo "(takes effect at next boot; docker/k3s are not restarted)"
echo "== DONE"
