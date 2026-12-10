#!/usr/bin/env bash
# MiniPaaS end-to-end OFFLINE test of the backend API:
#   register app -> deploy -> follow the build log (SSE) -> status RUNNING -> curl
#   http://<app>.localhost -> pod log -> cancel a finished build (409) -> delete app -> gone
# Run WITH THE ETHERNET CABLE UNPLUGGED:  ~/minipaas/scripts/api-e2e-test.sh
# No sudo. Log: ~/minipaas/logs/api-e2e-<timestamp>.log
# Uses the backend on 127.0.0.1:8080 if it runs; otherwise starts backend/target/*.jar
# (build it first: cd backend && mvn -q clean package -DskipTests) and stops it at the end.
# Like a real deploy it builds the COMMITTED state of the repo.
# Env overrides:
#   APP=<name>          default: apitest (not "demo": offline-build-test.sh uses demo.localhost)
#   REPO=<git url>      default: file://$HOME/minipaas
#   SUBDIR=<dir>        default: demo-app
#   EXPECT=<text>       default: "Hello from MiniPaaS" (what http://<app>.localhost must answer)
#   ALLOW_ONLINE=1      run it while online (dry run)
#   KEEP=1              don't delete the app at the end
#   FRESH=0             build REPO as it is. Default (1): build a throwaway copy of REPO with one
#                       extra commit (a timestamp file in the app's sources), so Docker's layer
#                       cache can't skip the Maven build: Maven really runs, from m2-repo only
set -uo pipefail
TS=$(date +%Y%m%d-%H%M%S)
LOGDIR=$HOME/minipaas/logs
LOG=$LOGDIR/api-e2e-$TS.log
mkdir -p "$LOGDIR"
exec > >(tee "$LOG") 2>&1

API=http://127.0.0.1:8080
APP=${APP:-apitest}
REPO=${REPO:-file://$HOME/minipaas}
SUBDIR=${SUBDIR:-demo-app}
EXPECT=${EXPECT:-Hello from MiniPaaS}
JAR=$(ls "$HOME"/minipaas/backend/target/minipaas-backend-*.jar 2>/dev/null | head -1)
BACKEND_PID=
OFFLINE=0
T0=$(date +%s)
WORK=$(mktemp -d)

step() { echo; echo "== [$(( $(date +%s) - T0 ))s] $*"; }
fail() { echo; echo "RESULT: FAIL - $*"; echo "log: $LOG"; exit 1; }
cleanup() {
  if [ -n "$BACKEND_PID" ]; then
    echo "stopping the backend this script started (pid $BACKEND_PID)"
    kill "$BACKEND_PID" 2>/dev/null; wait "$BACKEND_PID" 2>/dev/null
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
# http METHOD PATH [curl args...] -> body in $WORK/body, status in $CODE
http() { local m=$1 p=$2; shift 2; CODE=$(curl -s -o "$WORK/body" -w '%{http_code}' -X "$m" "$@" "$API$p"); }
expect() { [ "$CODE" = "$1" ] || { cat "$WORK/body"; echo; fail "$2: HTTP $CODE, expected $1"; }; }
field() { jq -r "$1" "$WORK/body"; }

step "0/10 network check"
ip -br addr show enp2s0 2>/dev/null
if curl -s --max-time 5 -o /dev/null https://registry-1.docker.io/v2/; then
  if [ "${ALLOW_ONLINE:-0}" = 1 ]; then echo "WARNING: internet reachable (ALLOW_ONLINE=1, continuing)"
  else fail "internet is reachable - unplug the cable first (or set ALLOW_ONLINE=1)"; fi
else echo "OK: no internet (registry-1.docker.io unreachable)"; OFFLINE=1; fi
command -v jq >/dev/null || fail "jq is not installed"

step "1/10 backend on $API"
if curl -s --max-time 2 -o /dev/null "$API/api/apps"; then
  echo "using the running backend"
else
  [ -n "$JAR" ] || fail "backend not running and no jar in backend/target (mvn -q clean package -DskipTests)"
  BLOG=$LOGDIR/api-e2e-backend-$TS.log
  echo "starting $(basename "$JAR") (log: $BLOG)"
  java -jar "$JAR" > "$BLOG" 2>&1 &
  BACKEND_PID=$!
  for i in $(seq 1 60); do
    curl -s --max-time 2 -o /dev/null "$API/api/apps" && break
    kill -0 "$BACKEND_PID" 2>/dev/null || { tail -20 "$BLOG"; BACKEND_PID=; fail "backend exited at start"; }
    sleep 1
  done
  curl -s --max-time 2 -o /dev/null "$API/api/apps" || fail "backend did not answer within 60 s"
  echo "backend up after $(( $(date +%s) - T0 ))s"
fi

if [ "${FRESH:-1}" = 1 ]; then
  step "2/10 throwaway copy of $REPO with a fresh commit (forces a real Maven build)"
  git clone -q "$REPO" "$WORK/repo" || fail "git clone $REPO"
  [ -d "$WORK/repo/$SUBDIR" ] || fail "no folder $SUBDIR in $REPO"
  if [ -d "$WORK/repo/$SUBDIR/src/main" ]; then # Maven sources: the stamp ends up in the jar
    mkdir -p "$WORK/repo/$SUBDIR/src/main/resources"; STAMP=$SUBDIR/src/main/resources/minipaas-e2e-stamp.txt
  else STAMP=$SUBDIR/minipaas-e2e-stamp.txt; fi
  echo "$TS" > "$WORK/repo/$STAMP"
  git -C "$WORK/repo" add "$STAMP"
  git -C "$WORK/repo" -c user.name=minipaas-e2e -c user.email=e2e@minipaas.invalid \
    commit -q -m "e2e stamp $TS" || fail "git commit in the copy"
  echo "$(git -C "$WORK/repo" log --oneline -1)  (+ $STAMP)"
  REPO=file://$WORK/repo
else
  step "2/10 FRESH=0: building $REPO as it is (Docker may reuse the cached Maven layer)"
fi

step "3/10 register $APP ($REPO, folder $SUBDIR)"
http DELETE "/api/apps/$APP"
case $CODE in 204) echo "removed a leftover $APP from an earlier run";; 404) ;; *) cat "$WORK/body"; fail "cleanup of old $APP: HTTP $CODE";; esac
http POST /api/apps -H 'Content-Type: application/json' \
  -d "$(jq -n --arg n "$APP" --arg g "$REPO" --arg s "$SUBDIR" '{name:$n, gitUrl:$g, subfolder:$s}')"
expect 201 "register"
echo "registered: $(field '"\(.name) status=\(.status)"')"

step "4/10 deploy"
http POST "/api/apps/$APP/deploy"
expect 202 "deploy"
ID=$(field .id)
echo "build $ID queued"

step "5/10 follow the build log (SSE /api/builds/$ID/logs)"
curl -s -N --max-time 600 "$API/api/builds/$ID/logs" > "$WORK/sse"
rc=$?
grep '^data:' "$WORK/sse" | sed 's/^data://' > "$WORK/buildlog"
grep -E '==> |<== |Offline:|Online:|Downloading from|BUILD (SUCCESS|FAILURE)|Total time|Live at|Pipeline finished|\] (SUCCEEDED|FAILED|CANCELLED)' "$WORK/buildlog" \
  | grep -v '^ *{' | cut -c1-160 | tail -30
grep -q '^event:end' "$WORK/sse" || fail "SSE stream ended without an 'end' event (curl exit $rc)"
END=$(grep -A1 '^event:end' "$WORK/sse" | grep '^data:' | sed 's/^data://')
echo "end event: $(echo "$END" | jq -c '{status, step, image, error}')"
[ "$(echo "$END" | jq -r .status)" = SUCCEEDED ] || fail "build $ID: $(echo "$END" | jq -r '"\(.status) in \(.step): \(.error)"')"
if [ "$OFFLINE" = 1 ]; then
  grep -q 'Offline: skipping the Maven cache warm-up' "$WORK/buildlog" \
    || fail "offline, but the backend did not skip the Maven warm-up"
  echo "backend detected offline: Maven warm-up skipped"
fi
dl=$(grep -c 'Downloading from' "$WORK/buildlog")
echo "Maven 'Downloading from' lines: $dl (expected 0 offline)"
if grep -qE '^ *#[0-9]+ .*BUILD SUCCESS' "$WORK/buildlog"; then
  echo "Maven ran inside docker build: BUILD SUCCESS"
elif [ "${FRESH:-1}" = 1 ]; then
  fail "no Maven 'BUILD SUCCESS' in the docker build output (layer cached?)"
else
  echo "note: Maven did not run in docker build (cached layer, FRESH=0)"
fi

step "6/10 app status"
for i in $(seq 1 15); do
  http GET "/api/apps/$APP"; expect 200 "get app"
  [ "$(field .status)" = RUNNING ] && break
  sleep 1
done
field '"status=\(.status) runtime=\(.runtime.state) ready=\(.runtime.ready)/\(.runtime.desired) url=\(.url) pods=\([.runtime.pods[].name] | join(","))"'
[ "$(field .status)" = RUNNING ] || fail "app status $(field .status), expected RUNNING"

step "7/10 curl http://$APP.localhost"
for i in $(seq 1 15); do
  out=$(curl -s --max-time 3 "http://$APP.localhost") && echo "$out" | grep -q "$EXPECT" && break
  sleep 1
done
echo "$out"
echo "$out" | grep -q "$EXPECT" || fail "http://$APP.localhost did not answer '$EXPECT'"

step "8/10 pod log (tail 5)"
http GET "/api/apps/$APP/logs?tail=5" -D "$WORK/headers"
expect 200 "pod log"
grep -i '^x-minipaas-pod' "$WORK/headers" | tr -d '\r'
cat "$WORK/body"

step "9/10 cancel the finished build -> 409"
http POST "/api/builds/$ID/cancel"
expect 409 "cancel finished build"
field .detail

if [ "${KEEP:-0}" = 1 ]; then
  step "10/10 KEEP=1: $APP stays deployed (delete: curl -X DELETE $API/api/apps/$APP)"
else
  step "10/10 delete $APP"
  http DELETE "/api/apps/$APP"; expect 204 "delete"
  http GET "/api/apps/$APP"; expect 404 "get deleted app"
  left=$(kubectl -n minipaas get deploy,svc,ingress -l "minipaas.dev/app=$APP" -o name 2>/dev/null)
  [ -z "$left" ] || fail "k8s objects left after delete: $left"
  echo "app gone: API 404, no Deployment/Service/Ingress left"
  for i in $(seq 1 10); do
    code=$(curl -s -o /dev/null --max-time 3 -w '%{http_code}' "http://$APP.localhost")
    [ "$code" = 404 ] && break
    sleep 1
  done
  echo "http://$APP.localhost -> $code (404 = Traefik, no route)"
  [ "$code" = 404 ] || fail "http://$APP.localhost still answers $code after delete"
fi

echo
echo "RESULT: PASS in $(( $(date +%s) - T0 ))s  (build $ID, maven downloads: $dl)"
echo "log: $LOG"
