# MiniPaaS

A self-hosted mini Heroku, built as a university group project for a
virtualization & containers course.

Give MiniPaaS a Git repository; it builds the app into a container image, deploys it on
Kubernetes and gives it its own URL — `http://<app>.localhost`. A small dashboard
manages the apps. Everything runs on a single Linux machine and works **without internet**,
so it can be demoed offline.

> **Status:** the environment and the build → deploy pipeline are set up and tested
> (online and with the network cable unplugged). The Spring Boot backend (`backend/`) works
> end to end: register an app, deploy it from Git (clone → build → push → k3s), live build and
> pod logs over SSE, app status from k3s, cancel builds, delete apps; tested end to end offline.
> The web dashboard is built on top of it (see [Dashboard](#dashboard)). Plans and progress:
> [docs/BACKEND_PLAN.md](docs/BACKEND_PLAN.md), [docs/DASHBOARD_PLAN.md](docs/DASHBOARD_PLAN.md).

## Architecture

```
 Git repo (local file:// or remote)
      │  git clone
      ▼
 docker buildx (BuildKit) ──────────── Maven deps from ~/minipaas/m2-repo
      │  docker build                   (pre-warmed local cache, mounted via
      │  --build-context m2=…            --build-context; no internet needed)
      ▼
 Local registry  localhost:5000   (registry:2 container)
      │  docker push / k3s pulls via /etc/rancher/k3s/registries.yaml
      ▼
 k3s (single-node Kubernetes)
      │  Deployment + Service + Ingress per app
      ▼
 Traefik ingress (built into k3s, host ports 80/443)
      │  routes by Host header
      ▼
 http://<app>.localhost   (*.localhost resolves to loopback — no DNS, no /etc/hosts)
```

| Component | Role |
|---|---|
| **Git** | Source of every app. MiniPaaS clones the repo (optionally a subfolder of it). |
| **Docker + buildx (BuildKit)** | Builds the image. Java apps use a multi-stage Dockerfile: `maven:3-eclipse-temurin-21` builds, `eclipse-temurin:21-jre` runs. |
| **`m2-repo/`** | Plain host directory holding all Maven dependencies, mounted into the build. Makes builds offline-capable and fast. Not committed (see `.gitignore`); rebuilt with `scripts/warm-m2.sh`. |
| **Registry `localhost:5000`** | Stores built images; k3s pulls from it over plain HTTP. |
| **k3s** | Runs each app as a Deployment + Service + Ingress. Node IP pinned to a dummy interface (`minipaas0`, `10.200.0.1`) so the cluster doesn't depend on the LAN. |
| **Traefik** | k3s's built-in ingress controller; maps `<app>.localhost` to the app's Service. |
| **Backend** (`backend/`) | Spring Boot (Java 21, Maven) + fabric8 Kubernetes client + JGit; drives the steps above through a REST API on `127.0.0.1:8080`. |
| **Dashboard** | Plain HTML/CSS/JS served by the backend at `http://127.0.0.1:8080/`; uses the same REST API. |

## Repository layout

```
backend/                      MiniPaaS backend (Spring Boot), see docs/BACKEND_PLAN.md
  src/main/resources/static/  the dashboard (HTML, CSS, JS modules), see docs/DASHBOARD_PLAN.md
demo-app/                     Spring Boot 4.2 demo app (+ the MiniPaaS Java Dockerfile)
docs/BACKEND_PLAN.md          backend design, API, stages, findings
docs/DASHBOARD_PLAN.md        dashboard design, pages, differences from the plan, test checklist
scripts/
  install-buildx.sh           sudo: install docker-buildx (BuildKit)
  fast-network-online.sh      sudo: network-online.target in ≤10 s when offline (for Docker)
  warm-m2.sh                  download an app's Maven deps into m2-repo/ (needs internet)
  offline-build-test.sh       end-to-end test: clone → build → push → deploy → curl
  api-e2e-test.sh             end-to-end test of the backend API (register → deploy → … → delete)
SETUP.md                      exact host setup, checks after reboot, troubleshooting, rollback
m2-repo/  logs/               local only, git-ignored
```

## Setup

The full, step-by-step record — including every file written under `/etc` and how to roll
each change back — is in **[SETUP.md](SETUP.md)**. In short, on Arch Linux:

1. Packages: `docker git jdk21-openjdk maven kubectl docker-buildx`; enable Docker; add your
   user to the `docker` group.
2. k3s: `curl -sfL https://get.k3s.io | sh -s - --write-kubeconfig-mode 644`, then copy
   `/etc/rancher/k3s/k3s.yaml` to `~/.kube/config`.
3. Registry: `docker run -d --restart=always -p 5000:5000 --name registry registry:2`, and
   `/etc/rancher/k3s/registries.yaml` mapping `localhost:5000` → `http://localhost:5000`.
4. Offline hardening (SETUP.md, Parts A–C): dummy interface `minipaas0` + k3s `node-ip`,
   k3s not waiting for `network-online.target`, and `scripts/fast-network-online.sh`.
5. While online: pull the base images and warm the Maven cache:
   ```bash
   docker pull maven:3-eclipse-temurin-21
   docker pull eclipse-temurin:21-jre
   scripts/warm-m2.sh file://$HOME/minipaas demo-app
   ```

Quick health check:

```bash
systemctl is-active docker k3s          # active, active
kubectl get nodes                       # Ready
curl -s http://localhost:5000/v2/_catalog
```

## Dashboard

The backend serves a web dashboard on the same port as its API. Start the backend and open it:

```bash
cd backend && mvn -q clean package -DskipTests
java -jar target/*.jar
# then open http://127.0.0.1:8080/ in a browser
```

- **Apps** (`/`): all apps with status, URL and last build; refreshes every 3 s.
- **New app** (`/new.html`): name, Git URL (`https://…` or `file:///…`), optional subfolder and
  port; "Deploy right away" starts the first build.
- **App page** (`/app.html?name=<app>`): Deploy / Delete, the live build log with the
  CLONE → WARM → BUILD → PUSH → DEPLOY steps and Cancel, build history (click a build to replay
  its log), the app's pod log (Follow for live), and the runtime state from k3s.

It needs no internet: no CDN, web fonts or external assets (`DashboardTest` checks this).
For a projector, the **A+** button in the header switches to large text; the app page keeps
two columns down to 1024 px wide. Tested in Firefox.

## Offline end-to-end test

`scripts/offline-build-test.sh` does what MiniPaaS will do, using only local resources:

1. checks that the internet is **not** reachable (refuses to run otherwise),
2. clones the repo (default: the committed state of `~/minipaas`, folder `demo-app`),
3. `docker build --no-cache` with the Maven cache (fails if Maven needs to download anything),
4. pushes to `localhost:5000`,
5. deploys `demo` (Deployment + Service + Ingress, with a readiness probe) and
6. curls `http://demo.localhost`, then prints `RESULT: PASS` or `RESULT: FAIL`.

```bash
# unplug the network cable, then:
scripts/offline-build-test.sh

# dry run while online
ALLOW_ONLINE=1 scripts/offline-build-test.sh

# another app / repo / folder
REPO=https://github.com/<user>/<repo>.git SUBDIR=. ALLOW_ONLINE=1 scripts/offline-build-test.sh
```

The log is written to `logs/offline-test-<timestamp>.log`. Commit changes to `demo-app/`
before testing them: the script builds what is committed, like a real deploy.

Last results (2026-12-04): online dry run **PASS in 22 s**; cable unplugged **PASS in 20 s**,
0 Maven downloads.

The same through the backend's API — register → deploy → SSE build log → status → curl →
pod log → delete:

```bash
cd backend && mvn -q clean package -DskipTests && cd ..   # the script starts the jar if needed
scripts/api-e2e-test.sh                      # cable unplugged
ALLOW_ONLINE=1 scripts/api-e2e-test.sh       # dry run while online
```

Log: `logs/api-e2e-<timestamp>.log`. See docs/BACKEND_PLAN.md, stage 10.

## Offline gotchas

- Every app you demo offline must have its dependencies in the cache: run
  `scripts/warm-m2.sh <repo> [subdir]` for it while online.
- No `# syntax=docker/dockerfile:…` line in Dockerfiles — it downloads the frontend image.
- Don't run `docker system prune -a` before a demo; it deletes the base images.
