# MiniPaaS — Environment Setup

Server: this Arch Linux PC (hostname `archlinux`). Set up and verified on 2026-12-04.

## What was installed

| Component | Version | How |
|---|---|---|
| Docker | 29.10.1 | already installed (pacman `docker`) |
| Git | 2.56.1 | already installed (pacman `git`) |
| OpenJDK | 21.0.13 | `pacman -S jdk21-openjdk` |
| Maven | 3.10.0 | `pacman -S maven` |
| kubectl | v1.37.3 | `pacman -S kubectl` (k3s installer therefore skipped its own kubectl symlink) |
| k3s | v1.37.3+k3s1 | `curl -sfL https://get.k3s.io \| sh -s - --write-kubeconfig-mode 644` |
| Local registry | `registry:2` | Docker container `registry`, port 5000 |

k3s also installed `/usr/local/bin/k3s`, `/usr/local/bin/crictl`,
`/usr/local/bin/k3s-killall.sh` and `/usr/local/bin/k3s-uninstall.sh`.

## What was configured

- **Docker**: `systemctl enable --now docker` (starts at boot). User `andrej` was
  already in the `docker` group, so no re-login was needed.
- **k3s**: systemd unit `k3s.service`, enabled at boot. Single node, built-in
  Traefik ingress listening on host ports 80/443 (via k3s ServiceLB / `svclb-traefik`).
- **Kubeconfig**: `/etc/rancher/k3s/k3s.yaml` copied to `~/.kube/config` (mode 600).
- **Registry access for k3s**: `/etc/rancher/k3s/registries.yaml`
  ```yaml
  mirrors:
    "localhost:5000":
      endpoint:
        - "http://localhost:5000"
  ```
- **Local registry**: `docker run -d --restart=always -p 5000:5000 --name registry registry:2`
  (`--restart=always` brings it back whenever Docker starts).
- **App URLs**: `http://<app>.localhost` — `*.localhost` resolves to loopback
  automatically (systemd-resolved / glibc, curl and browsers), no DNS or `/etc/hosts` needed.
  Note: the cluster is IPv4-only, so `::1` doesn't answer; clients fall back to
  `127.0.0.1` automatically.

## Verified smoke tests (then deleted)

1. `nginx:alpine` deployed as `hello` + ingress `hello.localhost` → `curl http://hello.localhost` returned the nginx welcome page.
2. Custom image `localhost:5000/test:v1` (nginx + "MiniPaaS works") built with Docker,
   pushed to the local registry, deployed as `test` + ingress `test.localhost` →
   `curl http://test.localhost` returned `<h1>MiniPaaS works</h1>`; k3s pulled it from the registry in ~0.3 s.

The image `test:v1` is still in the local registry (harmless). The deployment pattern for
an app is exactly:

```bash
docker build -t localhost:5000/<app>:<tag> <dir>
docker push localhost:5000/<app>:<tag>
kubectl create deployment <app> --image=localhost:5000/<app>:<tag>
kubectl expose deployment <app> --port=<containerPort>
kubectl create ingress <app> --rule="<app>.localhost/*=<app>:<containerPort>"
```

## Health check after a reboot

```bash
systemctl is-active docker k3s                  # both: active
kubectl get nodes                               # archlinux   Ready
kubectl -n kube-system get pods                 # coredns, traefik, svclb-traefik, ... Running
docker ps --filter name=registry                # registry   Up ...
curl -s http://localhost:5000/v2/_catalog       # {"repositories":[...]}
curl -s -o /dev/null -w '%{http_code}\n' http://localhost   # 404 = Traefik answering (no route yet)
```

Full end-to-end check (≈20 s):

```bash
kubectl create deployment hello --image=nginx:alpine
kubectl expose deployment hello --port=80
kubectl create ingress hello --rule="hello.localhost/*=hello:80"
kubectl rollout status deploy/hello && curl -s http://hello.localhost | grep title
kubectl delete ingress,service,deployment hello
```

## Troubleshooting

| Symptom | Check / fix |
|---|---|
| `kubectl` says connection refused | `sudo systemctl status k3s`, logs: `sudo journalctl -u k3s -e` |
| Pod stuck `ImagePullBackOff` from `localhost:5000` | `docker ps` (registry running?), `cat /etc/rancher/k3s/registries.yaml`, then `sudo systemctl restart k3s` |
| `curl http://x.localhost` connection refused | `kubectl -n kube-system get pods \| grep -E 'traefik\|svclb'`; check nothing else grabbed port 80: `ss -ltnp \| grep ':80 '` |
| Need to start over | `sudo /usr/local/bin/k3s-uninstall.sh` (removes k3s and all cluster data) |

## Offline demo — important

- All images needed so far (k3s system images, `nginx:alpine`, `registry:2`) are now
  cached locally. Any **new** base image a demo app needs (e.g. `eclipse-temurin:21`,
  `maven:3-eclipse-temurin-21`, `node:22-alpine`) must be pulled **before** going offline:
  `docker pull <image>`.
- k3s's node IP is pinned to `10.200.0.1` on the dummy interface `minipaas0`, so it no
  longer depends on the LAN (see "Offline hardening" below). Before the hardening it used
  `enp2s0` / `192.168.0.79`.
- Docker (and therefore the registry container) waits for `network-online.target`; with
  Part C below that target is reached within ~10 s even offline (default was up to 2 min).
- Rehearse: unplug the network, reboot, run the health check above.

### Offline app builds (Maven)

Everything a Java app build needs is local:

| What | Where |
|---|---|
| Base images | `maven:3-eclipse-temurin-21` (Maven 3.10.2, JDK 21.0.13), `eclipse-temurin:21-jre` — pulled 2026-12-04 |
| BuildKit | `docker-buildx` 0.39.1 (pacman), so `docker build` uses BuildKit |
| Maven cache | `~/minipaas/m2-repo` — plain directory on the host (59 MB after the demo app) |
| Demo app | `~/minipaas/demo-app/` — folder in the MiniPaaS repo, Spring Boot 4.2.0, `GET /` says hello |
| Scripts | `~/minipaas/scripts/` (`warm-m2.sh`, `offline-build-test.sh`, `install-buildx.sh`, `fast-network-online.sh`) |

**Why a host directory and not a BuildKit cache mount:** BuildKit's garbage collector
may delete cache mounts unused for ~48 h once the build cache grows past its limit, so a
cache warmed today could vanish before the demo. `~/minipaas/m2-repo` is never deleted
automatically, can be inspected and backed up.

**How the build uses it:** the Dockerfile mounts the repo from a *named build context*:

```dockerfile
RUN --mount=type=bind,from=m2,target=/m2,rw \
    mvn -B -Dmaven.repo.local=/m2 package -DskipTests
```
```bash
docker build --build-context m2=$HOME/minipaas/m2-repo -t localhost:5000/<app>:<tag> <dir>
```

- `rw` is required: Maven 3.10 writes lock files into the repo even when only reading
  (a read-only mount fails with `Could not open file channel for ... .lock`). BuildKit
  discards those writes after the step, so a build can never change the shared cache.
- No `# syntax=docker/dockerfile:1` line: it would download the Dockerfile frontend image
  from Docker Hub and break offline builds. The built-in frontend supports `--mount`.
- A dependency that is not in the cache fails offline (online, Maven downloads it into the
  build, but it is not kept). **Warm the cache for every app you'll demo, while online:**
  ```bash
  ~/minipaas/scripts/warm-m2.sh <git-url-or-local-repo> [subdir]
  ~/minipaas/scripts/warm-m2.sh file://$HOME/minipaas demo-app     # the demo app
  ```
  It runs the same image and Maven command as the build, as your user.
- If you re-pull `maven:3-eclipse-temurin-21` and the Maven version changes, re-run
  `warm-m2.sh` for your apps (newer Maven may need newer plugin versions).
- Don't run `docker system prune -a` / `docker image prune -a` before the demo: it deletes
  the base images (`docker builder prune` is harmless now; it doesn't touch `m2-repo`).

**End-to-end test** (clone → build `--no-cache` → push → deploy `demo` → curl
`http://demo.localhost`); it refuses to run if the internet is reachable:

```bash
~/minipaas/scripts/offline-build-test.sh                  # cable unplugged
ALLOW_ONLINE=1 ~/minipaas/scripts/offline-build-test.sh   # dry run online
REPO=<git-url> SUBDIR=<dir> ~/minipaas/scripts/offline-build-test.sh   # another app
```

It clones the **committed** state of `~/minipaas` (default `REPO=file://$HOME/minipaas`,
`SUBDIR=demo-app`), like MiniPaaS will clone a repo, so commit changes before testing them.
The demo app's original standalone history (1 commit) is kept at
`~/minipaas-demo-app-history.git`; before the first commit of the main repo, test with:

```bash
REPO=file://$HOME/minipaas-demo-app-history.git SUBDIR=. ALLOW_ONLINE=1 ~/minipaas/scripts/offline-build-test.sh
```

Logs: `~/minipaas/logs/offline-test-<timestamp>.log`. Online dry run on 2026-12-04:
PASS in 22 s, 0 Maven downloads. **Offline run (cable unplugged) on 2026-12-04: PASS in 20 s,
0 Maven downloads** (log `offline-test-20261204-162437.log`).

### Offline hardening (applied 2026-12-04)

**Part A — fixed node IP.** A systemd-networkd dummy interface gives k3s an address that
never depends on the LAN; it also carries a fallback default route (k3s needs one to exist).

```
# /etc/systemd/network/10-minipaas0.netdev
[NetDev]
Name=minipaas0
Kind=dummy

# /etc/systemd/network/10-minipaas0.network
[Match]
Name=minipaas0
[Link]
RequiredForOnline=no
[Network]
Address=10.200.0.1/32
ConfigureWithoutCarrier=yes
[Route]
# fallback default route; the DHCP route (metric 100) wins whenever the LAN is up
Destination=0.0.0.0/0
Metric=4096

# /etc/rancher/k3s/config.yaml
node-ip: 10.200.0.1
flannel-iface: minipaas0
```

**Part B — k3s doesn't wait for network-online.** On an offline boot,
`systemd-networkd-wait-online` stalls `network-online.target` for ~2 min. systemd drop-ins
**cannot remove** dependencies (`man systemd.unit`), so:

1. The two lines `Wants=network-online.target` and `After=network-online.target` were
   deleted from `/etc/systemd/system/k3s.service` (the k3s installer's unit). The original
   is backed up at `/etc/rancher/k3s/k3s.service.orig`.
   **Re-running the k3s installer (e.g. to upgrade) rewrites this file and the two lines come
   back** — re-apply by deleting them again, then `sudo systemctl daemon-reload`.
2. Drop-in `/etc/systemd/system/k3s.service.d/10-minipaas-no-wait-online.conf` orders k3s
   after `systemd-networkd` and waits up to 30 s for `minipaas0` to have `10.200.0.1`:

```
[Unit]
Wants=systemd-networkd.service
After=network.target systemd-networkd.service

[Service]
ExecStartPre=-/bin/sh -c 'for i in $$(seq 1 30); do ip -4 addr show dev minipaas0 2>/dev/null | grep -q "inet 10.200.0.1/" && exit 0; sleep 1; done; echo "minipaas0 not ready after 30s, starting k3s anyway" >&2'
```

**Part C — `network-online.target` within 10 s (for Docker).** Docker's unit has
`After=network-online.target`, which a drop-in can't remove, and editing it is undone by
pacman updates. Instead, `systemd-networkd-wait-online` (the service that defines when the
network is "online") gets a drop-in
`/etc/systemd/system/systemd-networkd-wait-online.service.d/10-minipaas-fast-offline.conf`:

```
[Service]
ExecStart=
ExecStart=-/usr/lib/systemd/systemd-networkd-wait-online --any --timeout=10
```

- `--any`: online once **one** required link is up (today only `enp2s0`; `minipaas0` has
  `RequiredForOnline=no` so it never counts). Matters only if Wi-Fi is added later.
- `--timeout=10`: give up after 10 s instead of 120 s.
- leading `-`: the expected offline timeout (exit 1) doesn't show as a failed unit.

Trade-offs: this is **system-wide**, but the only units that depend on
`network-online.target` here are `docker.service` and `archlinux-keyring-wkd-sync.service`
(check: `systemctl show network-online.target -p WantedBy -p RequiredBy`). An online boot
spent 7.7 s waiting for DHCP; on a network slower than 10 s, those units start before the
network is up (Docker doesn't care; the keyring sync retries on its next run). A real
timeout is only visible in `journalctl -u systemd-networkd-wait-online`.
Applied with `~/minipaas/scripts/fast-network-online.sh`.

With Part C in place, Part B is no longer strictly needed (k3s would wait ≤10 s); it's kept
because it's verified and saves those seconds. Rolling back only Part B is the way to get rid
of the "don't re-run the k3s installer" caveat.

Check it's active:

```bash
ip -br addr show minipaas0                 # minipaas0 ... 10.200.0.1/32
kubectl get nodes -o wide                  # INTERNAL-IP 10.200.0.1
systemctl show k3s -p After | grep -c network-online   # 0
systemctl cat k3s | grep minipaas          # drop-in is listed
systemctl show systemd-networkd-wait-online -p ExecStart | grep -o 'argv\[\]=[^;]*'
                                           # ... --any --timeout=10
```

Note: after the node-IP change, `metrics-server` showed `0/1 Ready` for ~1 min while it
re-scraped the kubelet at the new address; it recovered on its own. If it ever stays
unready: `kubectl -n kube-system rollout restart deploy/metrics-server`.

### Rollback

Undo in reverse order. Each part can be rolled back on its own.

**Undo Part C (network-online waits up to 2 min again):**

```bash
sudo rm /etc/systemd/system/systemd-networkd-wait-online.service.d/10-minipaas-fast-offline.conf
sudo rmdir /etc/systemd/system/systemd-networkd-wait-online.service.d   # only if now empty
sudo systemctl daemon-reload
systemctl show systemd-networkd-wait-online -p ExecStart | grep -o 'argv\[\]=[^;]*'
                                           # no --any/--timeout
```

Takes effect at next boot; nothing needs restarting.

**Undo Part B (k3s waits for network-online again):**

```bash
sudo cp /etc/rancher/k3s/k3s.service.orig /etc/systemd/system/k3s.service
sudo rm /etc/systemd/system/k3s.service.d/10-minipaas-no-wait-online.conf
sudo rmdir /etc/systemd/system/k3s.service.d      # only if now empty
sudo systemctl daemon-reload
sudo systemctl restart k3s
systemctl show k3s -p After | grep network-online   # should be listed again
```

**Undo Part A (k3s picks its node IP from the default route again):**

Part B's `ExecStartPre` waits for `minipaas0`; if you remove Part A but keep Part B, every
k3s start waits the full 30 s (harmless but slow). Undo Part B first.

```bash
sudo rm /etc/rancher/k3s/config.yaml
sudo rm /etc/systemd/network/10-minipaas0.netdev /etc/systemd/network/10-minipaas0.network
sudo networkctl reload
sudo ip link delete minipaas0       # reload doesn't remove an existing netdev
sudo systemctl restart k3s
kubectl wait --for=condition=Ready node --all --timeout=120s
kubectl get nodes -o wide           # INTERNAL-IP back to the LAN address (e.g. 192.168.0.79)
kubectl -n kube-system get pods     # all Running/Completed (metrics-server may take ~1 min)
ip route show default               # only the enp2s0 route remains
```

Then run the end-to-end `hello.localhost` check above.
