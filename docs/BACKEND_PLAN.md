# MiniPaaS backend — plan and status

Spring Boot backend in `backend/` that turns a Git repo into a running app at
`http://<name>.localhost`: clone → Maven cache warm-up → `docker build` with the shared Maven
cache → push to `localhost:5000` → Deployment + Service + Ingress on k3s.

Built in 10 stages; each stage ends with something runnable and tested, and is committed
separately.

| Stage | Content | Status |
|---|---|---|
| 1 | Skeleton, config properties, fabric8 API check | ✅ done |
| 2 | App registry REST API + validation | ✅ done |
| 3 | ProcessRunner + live build logs (file + listeners) | ✅ done |
| 4 | Pipeline steps: clone, warm, build, push | ✅ done |
| 5 | Build queue, worker, deploy API, restart recovery | ✅ done |
| 6 | Live build logs over SSE | ✅ done |
| 7 | Kubernetes: manifests, apply, rollout wait, DEPLOY step | ✅ done |
| 8 | App status from k3s + pod logs | ✅ done |
| 9 | Delete app completely, cancel builds | ✅ done |
| 10 | Offline API end-to-end test | 🔄 online run passes; offline run pending |

---

## Versions

| | Version |
|---|---|
| Spring Boot | 4.2.0 (Jackson 3, `spring-boot-starter-webmvc`, per-technology test starters) |
| Java / Maven | 21 / 3.10 |
| fabric8 kubernetes-client | 8.0.0, with `kubernetes-httpclient-jdk` (Vert.x 5 client excluded: no second Netty stack) |
| JGit | 7.8.1.202611041320-r |
| H2 | 2.5.x (file DB) |
| k3s | v1.37.3+k3s1 |

---

## Design decisions

1. **Runs on the host, not in k3s.** Needs the Docker CLI, `~/minipaas/m2-repo` and
   `~/.kube/config`. Binds to **`127.0.0.1:8080` only**; no authentication (local demo).
2. **Docker CLI via `ProcessBuilder`, not docker-java.** docker-java can't do
   `--build-context`; the CLI also mirrors `scripts/offline-build-test.sh` line by line.
   Commands are always argument lists, **never a shell**.
3. **Scripts are reimplemented as Java steps, not called.** Per-step status, log streaming
   and cancellation; `warm-m2.sh` would clone a second time. The scripts stay as manual tools.
4. **Maven warm-up only when online**: DNS lookup + TCP connect to `repo.maven.apache.org:443`
   with a **hard 2 s deadline, DNS included** (`ConnectivityCheck`). Offline it is skipped with a
   log line and the build uses the cache.
5. **Kubernetes:** namespace `minipaas`; labels `app.kubernetes.io/managed-by=minipaas`,
   `minipaas.dev/app=<name>`; fabric8 `serverSideApply()` (one call for create and update);
   rollout wait with an `observedGeneration` check; TCP readiness probe on the app port;
   native `preStop: sleep 5` so rolling updates don't drop requests. Pods carry
   `minipaas.dev/build=<id>` (template only, never in the selector) so a rollout watches exactly
   its own pods.
6. **Images:** `localhost:5000/<name>:b<buildId>`, labels `minipaas.app`, `minipaas.build`.
   A new tag per deploy → rolling update.
7. **Dockerfile:** the app's own `Dockerfile` in its subfolder; if there's only a `pom.xml`,
   the built-in Maven template (`templates/Dockerfile.maven`), written outside the clone and
   passed with `-f`.
8. **Builds:** single-thread executor → strictly one at a time, in order.
   `QUEUED → RUNNING → SUCCEEDED / FAILED / CANCELLED`. Cancel: a queued build is marked
   CANCELLED (row lock against the worker starting it); a running one = interrupt the worker
   thread, but only while the pipeline runs, never during the worker's own DB writes.
   **Once DEPLOY has started, cancel is refused (409)**: k3s is already rolling out the new
   version, a cancel would only stop MiniPaaS from watching it. Only a shutdown still interrupts.
9. **Storage:** `~/minipaas/data/` (git-ignored): `db/` (H2), `builds/<id>.log`,
   `work/<buildId>/` (clone, deleted after every build).
10. **Safety:** DNS-label names + reserved names; Git URLs only `https://` / `file:///`,
    no credentials in URLs; subfolder normalized and checked again against **real paths**
    after cloning (symlinks can't escape the clone).

---

## Package structure (`backend/src/main/java/dev/minipaas/backend`)

```
MinipaasApplication.java
config/
  MinipaasProperties.java        minipaas.* (paths, registry, namespace, domain, maven image, timeouts, sse-heartbeat)
  ClockConfig.java               replaceable Clock
  BuildExecutorConfig.java       single "build-worker" thread
  KubernetesConfig.java          two KubernetesClient beans (~/.kube/config, JDK HTTP client, 3 s connect):
                                 primary = 1 retry (status, logs, delete); "deployKubernetesClient" =
                                 5 retries, 1 s doubling (~30 s, KubeDeployer only)
app/
  App, AppRepository, AppService, AppController, AppValidator, AppStatus
  AppDeletion                    delete completely: k8s → DB → log files → local images
  AppNotFoundException, AppAlreadyExistsException, AppBusyException, InvalidAppException
  dto/ CreateAppRequest, AppResponse
build/
  Build, BuildStatus, BuildStep, BuildRepository
  BuildService                   enqueue, history, state changes, restart recovery
  BuildWorker                    runs builds, cancel (RunningBuild = interrupt gate), graceful stop,
                                 stale workspace cleanup
  BuildQueuedEvent               delivered after commit (@TransactionalEventListener)
  BuildController                deploy, history, build, text log, SSE log
  BuildLogStreamer               SSE subscriptions
  BuildNotFoundException, BuildNotCancellableException (409)
  LocalImages                    best effort: docker image rm of <registry>/<app>:* (label minipaas.app)
  dto/BuildResponse
  log/
    BuildLog, BuildLogHub, BuildLogListener, NoSuchBuildLogException
  pipeline/
    DeployPipeline, PipelineStep, PipelineListener, BuildContext, StepFailedException
    GitCloneStep, SourceLocator, ConnectivityCheck, MavenWarmStep, ImageBuildStep, ImagePushStep
    KubeDeployStep               DEPLOY: KubeDeployer + RouteCheck, prints "Live at <url>"
    FileTrees
k8s/
  KubeManifests                  pure: Namespace, Deployment, Service, Ingress + labels
  KubeDeployer                   server-side apply + rollout wait, fail fast, diagnostics (patient client)
  KubeAppCleaner                 delete Ingress, Service, Deployment by label (background propagation)
  RolloutStatus                  pure: kubectl-rollout-status rules (observedGeneration)
  PodDiagnostics                 pure: pod state text, fatal waiting reasons
  RouteCheck                     waits until Traefik routes <app>.<domain> (not its placeholder)
  DeploymentFailedException
  RuntimeStatusService           Deployment + pods → RuntimeState (evaluate() is pure)
  AppRuntime, RuntimeState       what k3s says about an app (in the app JSON as "runtime")
  PodLogService                  pick the pod, tail / previous / follow (LogWatch)
  PodLogStreamer                 pod log → SSE; SmartLifecycle ends open streams on shutdown
  KubernetesUnreachableException (503), NoPodException (404), PodLogUnavailableException (409)
process/
  Command, ProcessRunner, CommandFailedException
web/
  ApiExceptionHandler            RFC 9457 problem JSON, field errors under "errors"
  InvalidParameterException      out-of-range query parameter → 400 with "errors"
resources/
  application.yml, templates/Dockerfile.maven
```

---

## Data model

**`app`**

| Column | Notes |
|---|---|
| `id` | identity |
| `name` | unique (`uk_app_name`), DNS label ≤ 32 chars |
| `git_url` | `https://…` or `file:///…` |
| `subfolder` | normalized, `.` = repo root |
| `port` | container port, default 8080 |
| `created_at` | microsecond precision (as stored by H2) |

**`builds`**

| Column | Notes |
|---|---|
| `id` | identity; also the image tag `b<id>` and log file name |
| `app_id` | FK `fk_build_app` → `app.id` |
| `status` | QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED |
| `step` | CLONE, WARM, BUILD, PUSH, DEPLOY — current step, or the failing one |
| `git_url`, `subfolder`, `port` | **snapshot** taken when queued |
| `commit_sha`, `image` | results; `image` is recorded as soon as PUSH succeeds, so a build that fails in DEPLOY still names its (pushed) image |
| `queued_at`, `started_at`, `finished_at` | |
| `error` | user-facing message, max 2000 chars |

App status is **computed, never stored** (`AppService.status`), from the latest build and the
runtime state k3s reports, first match wins:

| Latest build | k3s runtime | App status |
|---|---|---|
| QUEUED / RUNNING | any | `BUILDING` |
| other | UNREACHABLE | `UNKNOWN` |
| other | RUNNING (≥ 1 pod ready) | `RUNNING` — also after a failed build: the previous version serves |
| FAILED | STARTING / DOWN / NOT_DEPLOYED | `FAILED` |
| SUCCEEDED / CANCELLED / none | STARTING / DOWN / NOT_DEPLOYED | same name |

Runtime state (`RuntimeStatusService.evaluate`): no Deployment → `NOT_DEPLOYED`; a ready pod →
`RUNNING`; 0 replicas, progress deadline exceeded, or a live pod that crashed / can't pull
(`PodDiagnostics.fatalReason`, restarts > 0, phase Failed/Succeeded) → `DOWN`; otherwise
`STARTING`. Pods shutting down (old ones during a rollout) don't count.

Schema: `spring.jpa.hibernate.ddl-auto=update` for now (switch to Flyway once it settles).

---

## REST API

| Method | Path | Result | Stage |
|---|---|---|---|
| POST | `/api/apps` | register `{name, gitUrl, subfolder?, port?}` → 201 + Location; 400 field errors; 409 duplicate | 2 ✅ |
| GET | `/api/apps` | list (by name) with `url`, `status`, `lastBuild`, `runtime`; 2 k3s calls for all apps; k3s down → `UNKNOWN`, still 200 | 2/8 ✅ |
| GET | `/api/apps/{name}` | one app; 404 | 2/8 ✅ |
| DELETE | `/api/apps/{name}` | 204; 409 while a build is queued/running (cancel first); 503 if k3s is unreachable (then nothing is deleted); removes k8s objects, builds, log files, local images | 2/5/9 ✅ |
| POST | `/api/apps/{name}/deploy` | 202 + `Location: /api/builds/{id}`; returns the already-queued build if there is one | 5 ✅ |
| GET | `/api/apps/{name}/builds` | build history, newest first | 5 ✅ |
| GET | `/api/builds/{id}` | status, step, commit, image, duration, error; 404 | 5 ✅ |
| POST | `/api/builds/{id}/cancel` | queued → CANCELLED at once; running → interrupted, waits ≤ 10 s: 200 with the final build, 202 if still stopping; 409 if already finished or the DEPLOY step has started; 404 | 9 ✅ |
| GET | `/api/builds/{id}/log` | log so far as `text/plain` | 5 ✅ |
| GET | `/api/builds/{id}/logs` | **SSE**: `build` → `line` (id = line no.) → `end`; `Last-Event-ID` / `?from=N` | 6 ✅ |
| GET | `/api/apps/{name}/logs?tail=200&previous=false` | pod log as `text/plain`, header `X-Minipaas-Pod`; `previous=true`: last run of a crashed container; `tail` 1–10000 | 8 ✅ |
| GET | `/api/apps/{name}/logs?follow=true&tail=200` | **SSE**: `pod` `{name, build}` → `line`… → `end` `{reason}`; no ids (not resumable) | 8 ✅ |

Errors are `application/problem+json`; validation errors carry `errors: {field: message}`.
Pod logs: no pod → 404; no log yet (container being created, no previous run) → 409 with
Kubernetes' message; k3s unreachable → 503.

`runtime` in the app JSON:
`{state, image, ready, desired, message, pods: [{name, build, phase, ready, restarts, reason, stopping, createdAt}]}`
— `message` explains STARTING / DOWN / UNREACHABLE (e.g. `pod demo-x: Running, CrashLoopBackOff, restarts 4`).

---

## Stages

### Stage 1 — Skeleton ✅
`pom.xml`, `MinipaasApplication`, `MinipaasProperties`, `application.yml`
(`127.0.0.1:8080`, H2 file DB). `data/` added to `.gitignore`; `build/ out/ bin/` anchored to
the repo root (they would have ignored the `build` package). fabric8 8.0.0 verified against
k3s with a throwaway program: `resource().fieldManager().forceConflicts().serverSideApply()`,
`waitUntilCondition`, `getLog`, `watchLog`, label queries, namespace delete.

### Stage 2 — App registry ✅
`App` entity, `AppValidator` (name, Git URL, subfolder; reports all field errors at once),
`AppService`, `AppController`, `ApiExceptionHandler`. 62 tests (validator rules + MockMvc).

### Stage 3 — Processes and build logs ✅
`ProcessRunner`: argument lists, merged stdout/stderr streamed line by line, stdin closed,
timeout and thread interrupt kill the **whole process tree**, 8 KB line cap.
`BuildLog`/`BuildLogHub`: every line flushed to `data/builds/<id>.log` and pushed to live
listeners; replay + subscribe under the same lock (no gaps, no duplicates); 20 MB cap;
failing listeners dropped. Includes a 20 000-line concurrency test.

### Stage 4 — Pipeline ✅
`DeployPipeline` runs CLONE → WARM → BUILD → PUSH in `data/work/<id>` (always deleted).
JGit shallow clone (cancel via progress monitor), `SourceLocator` (real-path checks, Maven
template), `MavenWarmStep` (online only, on a copy of the source, as the owner of
`m2-repo`), `ImageBuildStep`, `ImagePushStep`. Unit tests with a fake `ProcessRunner`;
`DockerPipelineTest` runs the real thing (opt-in, see below).

### Stage 5 — Queue and worker ✅
`Build` entity, `BuildService`, `BuildWorker` (single thread), deploy/history/build/log
endpoints, dedupe of queued deploys, app status + `lastBuild`, delete → 409 while building.
Restart: RUNNING → FAILED ("interrupted by a MiniPaaS restart"), QUEUED resumed, stale
workspaces deleted. Graceful stop (`@PreDestroy`) cancels the running build and records
CANCELLED. Fixes found by live SIGTERM tests: H2 shutdown race, orphaned warm-up containers.

### Stage 6 — SSE build logs ✅
`BuildLogStreamer`: per-client queue + virtual-thread sender (slow clients never block a
build), heartbeat comments (`minipaas.sse-heartbeat`, 15 s) detect clients that left an
idle build, resume via line ids. Queued builds wait in the hub and are attached when the log
opens. Tested over real HTTP.

### Stage 7 — Kubernetes deploy ✅
- `KubernetesConfig`: `KubernetesClient` bean from `~/.kube/config` (JDK HTTP client); creating
  it doesn't connect, so the backend starts while k3s is down.
- `KubeManifests` (pure): Deployment (1 replica, history 3, image `b<id>`, container `app`,
  TCP readiness probe, `preStop` sleep 5 s), Service (80 → app port), Ingress
  (`<name>.<domain>`, class `traefik`).
- `KubeDeployer`: namespace, Service, Ingress, Deployment via `serverSideApply` (field manager
  `minipaas`, `forceConflicts`); polls every 1 s with `RolloutStatus` (observedGeneration) and
  logs each change of rollout/pod state. **Fails fast** on `ImagePullBackOff`,
  `CrashLoopBackOff`, `InvalidImageName`, `CreateContainer*Error`, `RunContainerError`
  (a single `ErrImagePull` is retried); otherwise after `deploy-timeout`. On failure the build log
  gets pod state, the last 5 warning events and the crashed container's last 20 log lines; the
  error names the state, the last event and, if pods run but aren't ready, the probed port.
  Interrupt (cancel) → `InterruptedException`; applied objects stay.
- `RouteCheck`: after the rollout, waits ≤ 20 s until `http://<app>.<domain>` is no longer
  Traefik's placeholder (`404 page not found` / `no available server`); a missing route is only
  a warning line, the build still succeeds.
- `KubeDeployStep` = 5th step (DEPLOY); API errors → "is k3s running?" hint.
- Tests: unit tests for manifests, rollout rules, pod diagnostics, step, route check (166 total);
  `KubeDeployerTest` (tag `k8s`, namespace `minipaas-it`, deleted afterwards): deploy + curl,
  redeploy waits for the new pod, missing image fails fast, wrong port times out with hint, crash
  loop shows the app's output, interrupt stops the wait.
- Checked through the API (app `hello` = demo-app): first deploy 8 s, `curl http://hello.localhost`
  answers; redeploy while curling every 0.2 s: 0 errors in 74 requests; app on the wrong port fails
  in DEPLOY with "readiness check connects to port 9090 … connection refused".

### Stage 8 — Status and pod logs ✅
- **Image after PUSH:** `PipelineListener` (`stepStarted` / `stepSucceeded`) replaces the step
  consumer; the worker records commit + image on `stepSucceeded(PUSH)`.
- `RuntimeStatusService`: `status(app)` (2 calls) and `statusOfAll()` (2 calls for all apps, by
  label); never throws for a single app (→ `UNREACHABLE`). Merged in `AppService.status` (table
  above); the app JSON gains `runtime`. New `AppStatus.UNKNOWN`.
- `PodLogService`: picks the pod (live before stopping, ready before not ready, newest first;
  with `previous`, crashed pods first), `tail` (4 MB cap; fabric8 can't combine the cap with
  `previous`), `follow` (`watchLog`). `withReadyWaitTimeout(0)`: fabric8 would otherwise wait for
  the pod to be ready before reading the log, which is useless for a crashing app.
- `PodLogStreamer`: per client a reader and a sender virtual thread, heartbeats detect clients
  that left (then the Kubernetes stream is closed), 8 KB line cap, max 12 h per stream. `end`
  carries the reason (container stopped / pod replaced, the error Kubernetes reported, or
  shutdown). As a `SmartLifecycle` it ends open streams before the web server's graceful shutdown.
- `KubernetesConfig`: 1 retry, 3 s connect timeout (see findings).
- Tests (206 + 9 on k3s): merge table, runtime evaluation, pod choice, API (runtime JSON, list with
  k3s down, log errors), SSE over HTTP with a fake `LogWatch` (lines, end reasons, client leaving,
  shutdown); `RuntimeAndLogsK8sTest` (namespace `minipaas-it-rt`): not deployed, running + tail +
  live access-log line, crash → DOWN + previous log, never ready → STARTING. Spring tests mock
  `RuntimeStatusService`, so `mvn verify` never touches the real cluster. The SSE test client is
  now shared (`web/SseTestClient`), also used by `BuildLogSseTest`.
- Checked against the running backend: `hello` RUNNING with pod and build; tail with pod header;
  following `hello` across a redeploy showed the old pod's graceful shutdown, then `end`; build
  in progress → BUILDING; stopping the backend with a follow stream open took 0.46 s and the
  client got `end` "MiniPaaS is shutting down"; with an unreachable API server the list answers in
  ~0.1 s with every app `UNKNOWN`, logs → 503.

### Stage 9 — Delete and cancel ✅
- **Deploy client with retries** (fix after stage 8): a second client bean
  `deployKubernetesClient` (5 retries, 1 s doubling → waits 1+2+4+8+16 s) only for `KubeDeployer`,
  so a short k3s API hiccup doesn't fail a deploy. Status, logs and delete keep the fast client
  (1 retry). Checked with a fake API server answering 503: 2 vs. 6 requests. Trade-off: a deploy
  while k3s is down now fails after ~30 s instead of at once.
- **Cancel** `POST /api/builds/{id}/cancel`: `BuildService.cancelQueued` locks the row
  (`SELECT … FOR UPDATE`; `markRunning` takes the same lock) — QUEUED → CANCELLED, then
  `hub.close(id)` so waiting SSE clients get `end`; the worker skips it. RUNNING → the worker's
  `RunningBuild` interrupts the thread.
- **No cancel once DEPLOY has started** (added after stage 9): `RunningBuild.startDeploy()` runs
  in `stepStarted(DEPLOY)` before the step is recorded. If a cancel came first, it throws
  `InterruptedException` → CANCELLED in PUSH, nothing applied to k3s (`stepStarted` may now throw
  it). After it, `cancel()` returns false → 409 "can no longer be cancelled: the DEPLOY step has
  started …"; the build runs on. The decision is made under the gate's lock, so there is no race
  between the HTTP thread and the worker. Shutdown uses `forceCancel()` and still interrupts DEPLOY;
  only then does the build log note that the Deployment was already applied.
- **Interrupt gate** (`BuildWorker.RunningBuild`): interrupts are allowed only while the pipeline
  runs; the worker's DB writes inside it (`markStep`, `markPushed`) run `uninterruptibly` and the
  interrupt is delivered right after; a cancel after the pipeline is dropped (the result stands).
- **Graceful stop uses the same path:** `stop()` sets `stopping`, cancels the running build via the
  gate, `shutdown()` (queued tasks return at once and stay QUEUED → resumed on restart), and only
  falls back to `shutdownNow()` after 15 s.
- **Delete** (`AppDeletion`): busy → 409 before touching anything; `KubeAppCleaner` deletes Ingress,
  Service, Deployment by the labels `managed-by=minipaas` + `minipaas.dev/app=<name>` (k3s down →
  503, app unchanged); DB rows (busy checked again); then best effort: `data/builds/<id>.log`,
  local Docker image tags. Every step is repeatable, so a failed delete can just be retried.
- **Registry cleanup not done:** the registry container runs without
  `REGISTRY_STORAGE_DELETE_ENABLED`; enabling it means recreating the container (and a
  `registry garbage-collect` to actually free space). Images stay in the registry.
- Tests (220 + 10 on k3s; 224 with the DEPLOY refusal): gate unit tests, retry counts, cancel
  queued / running / in DEPLOY → 409 and the build succeeds / just before DEPLOY → DEPLOY never
  starts / not stopping in time / finished → 409, shutdown leaves queued builds QUEUED, delete busy → 409
  without touching k3s, delete with k3s down → 503 keeps the app, log files removed;
  `KubeDeployerTest.cleanerDeletesOnlyTheAppsObjects` (other app keeps serving, repeatable).
- Checked against the running backend: cancel in BUILD answered in 27 ms with no `docker build`
  left; cancel in DEPLOY logs the note; queued cancel → SSE `end` with CANCELLED, next build ran;
  delete while building → 409; delete → 204 in 0.3 s (3 objects, 4 logs, 2 image tags; the pod
  shut down gracefully); `hello` untouched; SIGTERM during BUILD → stopped in 0.46 s, build
  CANCELLED, queued build resumed and SUCCEEDED after the restart.

### Stage 10 — Offline API end-to-end test 🔄
`scripts/api-e2e-test.sh` drives the backend only through its API (plus `curl` / `kubectl` to check
the result). Log: `logs/api-e2e-<timestamp>.log`.

0. Network check: refuses to run if the internet is reachable (`ALLOW_ONLINE=1` for a dry run);
   jq required.
1. Uses the backend on `127.0.0.1:8080`, or starts `backend/target/*.jar` (log
   `logs/api-e2e-backend-<ts>.log`) and stops it again by PID at the end.
2. **Fresh commit** (default, `FRESH=0` to skip): clones `REPO` to a temp dir and commits a timestamp
   file into the app's `src/main/resources`. Without it, Docker's layer cache reused the
   `mvn package` layer (source unchanged) and the test never ran Maven; now it must, from `m2-repo`.
3. Register `apitest` (any leftover from an aborted run is deleted first) → 201.
4. Deploy → 202 + build id.
5. Follow `/api/builds/{id}/logs` (SSE) until `end`; requires SUCCEEDED, Maven `BUILD SUCCESS` inside
   `docker build`, and offline: "Offline: skipping the Maven cache warm-up". Counts Maven downloads.
6. App status `RUNNING` (runtime 1/1 ready). 7. `curl http://apitest.localhost` answers the demo page.
8. Pod log tail with `X-Minipaas-Pod`. 9. Cancel of the finished build → 409.
10. Delete → 204, then API 404, no Deployment/Service/Ingress left, the host answers Traefik's 404
    (`KEEP=1` skips the delete).

Overrides: `APP`, `REPO`, `SUBDIR`, `EXPECT` (text the app must answer).

Results:
- Online dry run (2026-12-10): **PASS in 22 s** (backend started by the script, ~6 s), build ~14 s
  with Maven running in `docker build`, 0 downloads; refuses to run without `ALLOW_ONLINE=1`.
- Offline, first run (2026-12-10): **PASS in 155 s**, but WARM took **130.1 s** although it
  skipped the warm-up: the connectivity check's DNS lookup hung (see findings). Fixed:
  `ConnectivityCheck` runs lookup + connect on a virtual thread and the caller waits at most 2 s;
  the connect gets only what the lookup left. A cancel during the check now stops WARM at once
  (no misleading "Offline" line). 7 tests (`ConnectivityCheckTest`: hanging lookup with the real
  budget → false in ~2.0 s, connect that ignores its timeout, lookup that uses up the budget never
  connects, real connect / refused, interrupt); 231 in total. Online dry run after the fix: PASS in 24 s.
- Offline, after the fix: pending.

---

## Later (after stage 10)

- **Dashboard**: plan in [DASHBOARD_PLAN.md](DASHBOARD_PLAN.md).
- **Enable registry deletes + image cleanup.** Recreate the `registry` container with
  `REGISTRY_STORAGE_DELETE_ENABLED=true`; on app delete, delete its manifests from the registry
  (`DELETE /v2/<name>/manifests/<digest>`), then run `registry garbage-collect` to free the space.
  Optionally keep only the last N images per app. Today images stay in the registry (stage 9).
- Schema migrations with Flyway instead of `ddl-auto=update`.

---

## Findings and gotchas

- **Offline, Java's DNS lookup can hang for minutes.** `new InetSocketAddress(host, port)` resolves
  with no timeout; the 2 s `connect` timeout only starts after it. With the cable unplugged,
  systemd-resolved kept retrying its servers (the `minipaas0` fallback route drops the packets) and
  the lookup took ~130 s. The old comment ("offline, a DNS lookup fails immediately") was true only
  without a default route. Any lookup that must be quick needs its own deadline.

- **fabric8 retries ~20 s by default.** With k3s down, each request was retried 10 times with
  exponential backoff: the app list took 19 s. Now 1 retry + 3 s connect timeout → ~0.1 s for reads;
  the deploy path has its own client with ~30 s of retries (stage 9). `requestRetryBackoffLimit` is
  the number of *retries* (limit 5 → 6 requests); 5xx answers are retried too.
- **Interrupting the worker is only safe in the pipeline.** Hikari refuses to hand a connection to
  an interrupted thread, so an interrupt during `markStep` turned a cancel into "internal error".
  Hence the interrupt gate (`RunningBuild`).
- **Channel-based file streams die on interrupt.** `Files.newBufferedWriter` writes through a
  `FileChannel`, which is closed for good (`ClosedByInterruptException`) when the writing thread is
  interrupted: the build log file would lose every later line, including "CANCELLED". `BuildLog`
  now writes through a `FileOutputStream`.
- **fabric8's delete result** names kinds as `Ingress` / `Service` / `Deployment` (not the plural
  resource names).
- **A deleted namespace can linger.** An aborted k8s test run left `minipaas-it` with old objects;
  the next run reused them (stale "progress deadline exceeded"). Both k8s test classes now delete
  their namespace and wait until it is gone before starting. (`kubectl get ns` AGE is the time since
  creation, not since deletion started.)
- **fabric8 waits for pod readiness before reading logs** (5 s by default) — set
  `withReadyWaitTimeout(0)`, or a crash-looping app's log takes 5 s per request.

- **Ready ≠ reachable.** For ~1 s after the pod is ready Traefik still answers
  `no available server` (it hasn't seen the endpoints). Hence `RouteCheck` before "Live at".
- **Rolling updates dropped requests without `preStop`.** The old pod got SIGTERM while Traefik
  still sent traffic to it: one 502 and one 504 per redeploy. `preStop: sleep 5` (native sleep
  action, no `sleep` binary needed in the image) → 0 errors. Pods created before that change don't
  have it, so the first redeploy after upgrading can still drop a request.
- **`scripts/offline-build-test.sh` deploys `demo` in namespace `default`** with the host
  `demo.localhost`. A MiniPaaS app named `demo` (namespace `minipaas`) gets the same host, and
  Traefik then has two Ingresses for it. Before deploying `demo` through the API:
  `kubectl -n default delete ingress,service,deployment demo` (the script recreates them when run).

- **Rollout wait needs `observedGeneration`.** Right after an update, the Deployment status
  still describes the *old* generation, which already satisfies "updated = ready = 1"; the
  wait returns before the new pod exists. Require
  `status.observedGeneration >= metadata.generation` (what `kubectl rollout status` does).
- **H2 `DB_CLOSE_ON_EXIT=FALSE`.** Without it, H2's own JVM shutdown hook closes the DB in
  parallel with Spring's shutdown, and the worker can't record CANCELLED
  ("Database is already closed"). Spring/Hikari now close it after `@PreDestroy`.
- **Warm-up containers use the label `minipaas.warm`, never `minipaas.build`.** Containers
  inherit their image's labels; app images carry `minipaas.build`, so a sweep on that label
  would delete users' stopped app containers. Killing `docker run` while the daemon creates
  the container leaves it in state `created` (`--rm` never applies): the step runs
  `docker rm -f minipaas-warm-<id>` and sweeps `created`/`exited` warm-up containers before
  each warm-up.
- **Docker's layer cache can hide Maven.** Redeploying unchanged source gives `CACHED` for the
  `mvn package` layer: the build succeeds without Maven running, so it proves nothing about offline
  dependencies. `api-e2e-test.sh` therefore builds a copy with a fresh commit.
- **Builds use committed code.** The pipeline clones the repo, so uncommitted changes (e.g.
  to `demo-app/`) are not built. Same for `scripts/offline-build-test.sh`.
- **Maven 3.10 needs a writable repo** even when only reading (lock files). The Dockerfile
  mounts `m2` with `rw`; BuildKit discards the writes after the step.
- **No `# syntax=` line in Dockerfiles** — it downloads the Dockerfile frontend from Docker Hub
  and breaks offline builds.
- **Test config:** overrides live in `src/test/resources/config/application.yml` (layered on
  top of the main file; a root `application.yml` in test resources would *replace* it).
  After moving resources, use `mvn clean` (a stale `target/test-classes/application.yml`
  shadows the main config).
- **Test data dir is unique per run** (`${java.io.tmpdir}/minipaas-test-data-${random.uuid}`):
  the in-memory DB restarts build ids at 1, and old `<id>.log` files must not match.
  Related: `BuildLogHub` decides live / finished / waiting from the build's state, never from
  "does a log file exist".
- **The in-memory test DB is shared by all Spring test contexts in the JVM**
  (`DB_CLOSE_DELAY=-1`): delete `builds` before `app` in test cleanup (FK).
- **Spring beans with two constructors** need `@Autowired` on the one Spring should use
  (`BuildLogHub`, `DeployPipeline`).
- **Graceful stop:** `BuildWorker.stop()` (`@PreDestroy`) interrupts the running build and
  waits up to 15 s; the executor bean uses `destroyMethod = "shutdownNow"` so stopping never
  waits for a whole build.
- **Don't `pkill -f` the jar from a shell whose command line contains the jar name** — it
  kills the shell. Use the PID (`$!`).

---

## Running

```bash
cd ~/minipaas/backend
mvn clean verify                                   # unit + Spring tests (224), no Docker/k3s needed
mvn verify -Dtest.excludedGroups= -Dgroups=docker  # DockerPipelineTest: real clone/warm/build/push
mvn verify -Dtest.excludedGroups= -Dgroups=k8s     # KubeDeployerTest + RuntimeAndLogsK8sTest on k3s (10, ~1.5 min)
java -jar target/minipaas-backend-0.1.0-SNAPSHOT.jar
```

Docker tests need Docker + buildx, the registry on `localhost:5000`, `~/minipaas/m2-repo` and a
committed `~/minipaas` repo. They leave tags in the registry repositories `pipeline-it` and
`pipeline-it-template`; local copies can be removed with
`docker images 'localhost:5000/pipeline-it*' -q | xargs -r docker rmi`.
k8s tests need k3s, Traefik on port 80, `localhost:5000/test:v1` in the registry (nginx, from
SETUP.md) and Docker for the crash tests (push `localhost:5000/minipaas-it-crash:b1` / `:b2`).
They use the namespaces `minipaas-it` and `minipaas-it-rt` and delete them afterwards.

Reset local state: stop the backend, `rm -rf ~/minipaas/data`.

Quick API tour:

```bash
curl -s -X POST localhost:8080/api/apps -H 'Content-Type: application/json' \
  -d '{"name":"demo","gitUrl":"file:///home/andrej/minipaas","subfolder":"demo-app"}'
ID=$(curl -s -X POST localhost:8080/api/apps/demo/deploy | grep -oE '"id":[0-9]+' | head -1 | cut -d: -f2)
curl -N localhost:8080/api/builds/$ID/logs          # live log, ends with the build
curl -s localhost:8080/api/apps/demo
curl http://demo.localhost                          # after the build: SUCCEEDED, step DEPLOY
curl -s localhost:8080/api/apps/demo                # status RUNNING, runtime.pods
curl -s 'localhost:8080/api/apps/demo/logs?tail=20' # the app's own log
curl -N 'localhost:8080/api/apps/demo/logs?follow=true&tail=5'   # live, ends with the pod
curl -s -X POST localhost:8080/api/builds/$ID/cancel   # while queued or running
curl -s -X DELETE localhost:8080/api/apps/demo      # k8s objects, builds, logs, local images
kubectl -n minipaas get deploy,svc,ingress,pods
```
