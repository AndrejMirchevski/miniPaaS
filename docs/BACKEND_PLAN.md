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
| 7 | Kubernetes: manifests, apply, rollout wait, DEPLOY step | ⏳ next |
| 8 | App status from k3s + pod logs | ⬜ |
| 9 | Delete app completely, cancel builds | ⬜ |
| 10 | Offline API end-to-end test | ⬜ |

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
4. **Maven warm-up only when online** (2 s TCP connect to `repo.maven.apache.org:443`).
   Offline it is skipped with a log line and the build uses the cache.
5. **Kubernetes:** namespace `minipaas`; labels `app.kubernetes.io/managed-by=minipaas`,
   `minipaas.dev/app=<name>`; fabric8 `serverSideApply()` (one call for create and update);
   rollout wait with an `observedGeneration` check; TCP readiness probe on the app port.
6. **Images:** `localhost:5000/<name>:b<buildId>`, labels `minipaas.app`, `minipaas.build`.
   A new tag per deploy → rolling update.
7. **Dockerfile:** the app's own `Dockerfile` in its subfolder; if there's only a `pom.xml`,
   the built-in Maven template (`templates/Dockerfile.maven`), written outside the clone and
   passed with `-f`.
8. **Builds:** single-thread executor → strictly one at a time, in order.
   `QUEUED → RUNNING → SUCCEEDED / FAILED / CANCELLED`. Cancel = interrupt the worker thread.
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
  KubernetesConfig.java          (stage 7) KubernetesClient bean
app/
  App, AppRepository, AppService, AppController, AppValidator, AppStatus
  AppNotFoundException, AppAlreadyExistsException, AppBusyException, InvalidAppException
  dto/ CreateAppRequest, AppResponse
build/
  Build, BuildStatus, BuildStep, BuildRepository
  BuildService                   enqueue, history, state changes, restart recovery
  BuildWorker                    runs builds, graceful stop, stale workspace cleanup
  BuildQueuedEvent               delivered after commit (@TransactionalEventListener)
  BuildController                deploy, history, build, text log, SSE log
  BuildLogStreamer               SSE subscriptions
  BuildNotFoundException
  dto/BuildResponse
  log/
    BuildLog, BuildLogHub, BuildLogListener, NoSuchBuildLogException
  pipeline/
    DeployPipeline, PipelineStep, BuildContext, StepFailedException
    GitCloneStep, SourceLocator, ConnectivityCheck, MavenWarmStep, ImageBuildStep, ImagePushStep
    KubeDeployStep               (stage 7)
    FileTrees
k8s/                             (stages 7-9)
  KubeManifests, KubeDeployer, RuntimeStatusService, PodLogService
process/
  Command, ProcessRunner, CommandFailedException
web/
  ApiExceptionHandler            RFC 9457 problem JSON, field errors under "errors"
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
| `commit_sha`, `image` | results |
| `queued_at`, `started_at`, `finished_at` | |
| `error` | user-facing message, max 2000 chars |

App status is **computed, never stored**: latest build QUEUED/RUNNING → `BUILDING`,
FAILED → `FAILED`; from stage 8 the Deployment's readiness gives `STARTING` / `RUNNING` /
`DOWN`; never built → `NOT_DEPLOYED`.

Schema: `spring.jpa.hibernate.ddl-auto=update` for now (switch to Flyway once it settles).

---

## REST API

| Method | Path | Result | Stage |
|---|---|---|---|
| POST | `/api/apps` | register `{name, gitUrl, subfolder?, port?}` → 201 + Location; 400 field errors; 409 duplicate | 2 ✅ |
| GET | `/api/apps` | list (by name) with `url`, `status`, `lastBuild` | 2 ✅ (status from k3s: 8) |
| GET | `/api/apps/{name}` | one app; 404 | 2 ✅ |
| DELETE | `/api/apps/{name}` | 204; 409 while a build is queued/running; deletes build history | 2/5 ✅ (k8s + files: 9) |
| POST | `/api/apps/{name}/deploy` | 202 + `Location: /api/builds/{id}`; returns the already-queued build if there is one | 5 ✅ |
| GET | `/api/apps/{name}/builds` | build history, newest first | 5 ✅ |
| GET | `/api/builds/{id}` | status, step, commit, image, duration, error; 404 | 5 ✅ |
| GET | `/api/builds/{id}/log` | log so far as `text/plain` | 5 ✅ |
| GET | `/api/builds/{id}/logs` | **SSE**: `build` → `line` (id = line no.) → `end`; `Last-Event-ID` / `?from=N` | 6 ✅ |
| GET | `/api/apps/{name}/logs?tail=200&follow=false` | pod logs; `follow=true` → SSE | 8 |

Errors are `application/problem+json`; validation errors carry `errors: {field: message}`.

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

### Stage 7 — Kubernetes deploy ⏳
- `KubernetesConfig`: `KubernetesClient` bean from `~/.kube/config` (JDK HTTP client).
- `KubeManifests` (pure, unit-tested): Deployment (1 replica, image `b<id>`, container port,
  TCP readiness probe, labels), Service (port 80 → app port), Ingress (host
  `<name>.localhost`, Traefik).
- `KubeDeployer`: ensure namespace `minipaas`; `serverSideApply` with field manager
  `minipaas` + `forceConflicts`; wait for rollout (`deployTimeout`, **with the
  observedGeneration check**); on timeout fail with pod status/events in the message.
- `KubeDeployStep` as the 5th pipeline step (DEPLOY); `DeployPipeline` constructor extended.
- Check: deploying `demo` through the API → `curl http://demo.localhost` answers.

### Stage 8 — Status and pod logs
- `RuntimeStatusService`: Deployment readiness → `RUNNING` / `STARTING` / `DOWN` /
  `NOT_DEPLOYED`, merged with the latest build in `AppService.status`.
- `PodLogService`: tail (`getLog`) and follow (`watchLog` → SSE, same pattern as stage 6).
- `GET /api/apps/{name}/logs?tail=&follow=`.

### Stage 9 — Delete and cancel
- Cancel queued builds (mark CANCELLED + `hub.close(id)` so SSE clients get `end`), cancel
  the running one (`Future.cancel(true)` → interrupt; needs the worker to keep its Future).
- Delete k8s resources by label `minipaas.dev/app=<name>`, then DB rows, then
  `data/builds/<id>.log` files.
- Optional: registry image cleanup (needs `REGISTRY_STORAGE_DELETE_ENABLED=true` on the
  registry container).

### Stage 10 — Offline API end-to-end test
`scripts/api-e2e-test.sh`: register → deploy → follow SSE log → curl `<app>.localhost`,
refusing to run if the internet is reachable (like `offline-build-test.sh`); run once with
`ALLOW_ONLINE=1`, then with the cable unplugged.

---

## Findings and gotchas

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
mvn clean verify                                   # unit + Spring tests (140), no Docker needed
mvn verify -Dtest.excludedGroups= -Dgroups=docker  # DockerPipelineTest: real clone/warm/build/push
java -jar target/minipaas-backend-0.1.0-SNAPSHOT.jar
```

Docker tests need Docker + buildx, the registry on `localhost:5000`, `~/minipaas/m2-repo` and a
committed `~/minipaas` repo. They leave tags in the registry repositories `pipeline-it` and
`pipeline-it-template`; local copies can be removed with
`docker images 'localhost:5000/pipeline-it*' -q | xargs -r docker rmi`.

Reset local state: stop the backend, `rm -rf ~/minipaas/data`.

Quick API tour:

```bash
curl -s -X POST localhost:8080/api/apps -H 'Content-Type: application/json' \
  -d '{"name":"demo","gitUrl":"file:///home/andrej/minipaas","subfolder":"demo-app"}'
ID=$(curl -s -X POST localhost:8080/api/apps/demo/deploy | grep -oE '"id":[0-9]+' | head -1 | cut -d: -f2)
curl -N localhost:8080/api/builds/$ID/logs          # live log, ends with the build
curl -s localhost:8080/api/apps/demo
```
