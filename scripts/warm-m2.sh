#!/usr/bin/env bash
# MiniPaaS: download all Maven dependencies + plugins of an app into the shared
# offline cache ~/minipaas/m2-repo. Needs internet. No sudo.
# Uses the SAME image and Maven command as the Dockerfile build, so the cache contains
# exactly what the build needs.
#   usage: warm-m2.sh <git-url-or-local-repo> [subdir]
#   e.g.   warm-m2.sh file://$HOME/minipaas demo-app
set -euo pipefail
SRC=${1:?usage: warm-m2.sh <git-url-or-local-repo> [subdir]}
SUBDIR=${2:-.}
M2=${MINIPAAS_M2:-$HOME/minipaas/m2-repo}
IMAGE=maven:3-eclipse-temurin-21
mkdir -p "$M2"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
git clone -q --depth 1 "$SRC" "$WORK/src"
before=$(du -sm "$M2" | cut -f1)
docker run --rm --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e MAVEN_CONFIG=/tmp/.m2 \
  -v "$M2":/m2 -v "$WORK/src/$SUBDIR":/src -w /src \
  "$IMAGE" mvn -B -q -Dmaven.repo.local=/m2 package -DskipTests
echo "m2-repo: ${before} MB -> $(du -sm "$M2" | cut -f1) MB  ($M2)"
