#!/usr/bin/env bash
# MiniPaaS: install the Docker buildx plugin (BuildKit), needed for
# `RUN --mount=...` and `docker build --build-context`.
# Run with: sudo bash ~/minipaas/scripts/install-buildx.sh   (needs internet)
set -euo pipefail
exec > >(tee /tmp/minipaas-install-buildx.log) 2>&1
echo "== pacman: install docker-buildx (--needed skips it if already installed)"
pacman -S --needed --noconfirm docker-buildx
echo "== check"
sudo -u "${SUDO_USER:-root}" docker buildx version
echo "== DONE"
