#!/usr/bin/env bash
# MiniPaaS end-to-end OFFLINE test: git clone -> docker build (Maven from the local cache)
# -> push to localhost:5000 -> deploy on k3s -> curl http://demo.localhost
# Run WITH THE ETHERNET CABLE UNPLUGGED:  ~/minipaas/scripts/offline-build-test.sh
# No sudo. Log: ~/minipaas/logs/offline-test-<timestamp>.log
# Builds the COMMITTED state of the repo (like MiniPaaS will), not the working tree.
# Env overrides:
#   REPO=<git url>      default: file://$HOME/minipaas  (this repo)
#   SUBDIR=<dir>        default: demo-app  (app folder inside REPO; "." for repo root)
#   ALLOW_ONLINE=1      run it while online (dry run of the pipeline)
set -uo pipefail
TS=$(date +%Y%m%d-%H%M%S)
LOG=$HOME/minipaas/logs/offline-test-$TS.log
mkdir -p "$(dirname "$LOG")"
exec > >(tee "$LOG") 2>&1

REPO=${REPO:-file://$HOME/minipaas}
SUBDIR=${SUBDIR:-demo-app}
M2=$HOME/minipaas/m2-repo
APP=demo
IMAGE=localhost:5000/$APP:$TS
T0=$(date +%s)
step() { echo; echo "== [$(( $(date +%s) - T0 ))s] $*"; }
fail() { echo; echo "RESULT: FAIL - $*"; echo "log: $LOG"; exit 1; }

step "0/5 network check"
ip -br addr show enp2s0 2>/dev/null
if curl -s --max-time 5 -o /dev/null https://registry-1.docker.io/v2/; then
  if [ "${ALLOW_ONLINE:-0}" = 1 ]; then echo "WARNING: internet reachable (ALLOW_ONLINE=1, continuing)"
  else fail "internet is reachable - unplug the cable first (or set ALLOW_ONLINE=1)"; fi
else echo "OK: no internet (registry-1.docker.io unreachable)"; fi

step "1/5 git clone $REPO (app: $SUBDIR)"
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
git clone -q --depth 1 "$REPO" "$WORK/src" || fail "git clone (nothing committed yet?)"
git -C "$WORK/src" log --oneline -1
SRC=$WORK/src/$SUBDIR
[ -f "$SRC/Dockerfile" ] || fail "no Dockerfile in $SUBDIR"

step "2/5 docker build --no-cache (Maven deps from $M2)"
docker build --no-cache --progress=plain --build-context m2="$M2" -t "$IMAGE" "$SRC" \
  > "$WORK/build.log" 2>&1
rc=$?
grep -E 'Downloading from|BUILD (SUCCESS|FAILURE)|ERROR|Total time|failed to|DONE [0-9.]+s$' "$WORK/build.log" | tail -25
[ $rc -eq 0 ] || { echo "--- last 40 lines of build output:"; tail -40 "$WORK/build.log"; fail "docker build (exit $rc)"; }
dl=$(grep -c 'Downloading from' "$WORK/build.log")
echo "Maven 'Downloading from' lines: $dl (expected 0)"

step "3/5 docker push $IMAGE"
docker push -q "$IMAGE" || fail "docker push"

step "4/5 deploy $APP on k3s"
kubectl apply -f - <<EOF || fail "kubectl apply"
apiVersion: apps/v1
kind: Deployment
metadata: {name: $APP, labels: {app: $APP}}
spec:
  replicas: 1
  selector: {matchLabels: {app: $APP}}
  template:
    metadata: {labels: {app: $APP}}
    spec:
      containers:
      - name: $APP
        image: $IMAGE
        ports: [{containerPort: 8080}]
        readinessProbe:
          httpGet: {path: /, port: 8080}
          initialDelaySeconds: 3
          periodSeconds: 2
---
apiVersion: v1
kind: Service
metadata: {name: $APP}
spec:
  selector: {app: $APP}
  ports: [{port: 80, targetPort: 8080}]
---
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata: {name: $APP}
spec:
  rules:
  - host: $APP.localhost
    http:
      paths:
      - {path: /, pathType: Prefix, backend: {service: {name: $APP, port: {number: 80}}}}
EOF
kubectl rollout status deploy/$APP --timeout=180s || { kubectl describe pod -l app=$APP | tail -20; fail "rollout"; }
kubectl get pod -l app=$APP -o wide

step "5/5 curl http://$APP.localhost"
for i in $(seq 1 15); do
  out=$(curl -s --max-time 3 "http://$APP.localhost") && echo "$out" | grep -q "Hello from MiniPaaS" && break
  sleep 1
done
echo "$out"
echo "$out" | grep -q "Hello from MiniPaaS" || fail "curl did not return the demo page"

echo
echo "RESULT: PASS in $(( $(date +%s) - T0 ))s  (image $IMAGE, maven downloads: $dl)"
echo "log: $LOG"
