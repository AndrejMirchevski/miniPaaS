package dev.minipaas.backend.app;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.validation.Valid;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.minipaas.backend.app.dto.AppResponse;
import dev.minipaas.backend.app.dto.CreateAppRequest;
import dev.minipaas.backend.build.Build;
import dev.minipaas.backend.build.dto.BuildResponse;
import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.k8s.AppRuntime;
import dev.minipaas.backend.k8s.KubernetesUnreachableException;
import dev.minipaas.backend.k8s.PodLogService;
import dev.minipaas.backend.k8s.PodLogStreamer;
import dev.minipaas.backend.k8s.RuntimeStatusService;
import dev.minipaas.backend.web.InvalidParameterException;

@RestController
@RequestMapping("/api/apps")
public class AppController {

    /** Response header naming the pod a log came from. */
    static final String POD_HEADER = "X-Minipaas-Pod";

    private final AppService service;
    private final RuntimeStatusService runtime;
    private final PodLogService podLogs;
    private final PodLogStreamer podLogStreamer;
    private final MinipaasProperties props;
    private final AppDeletion deletion;

    public AppController(AppService service, RuntimeStatusService runtime, PodLogService podLogs,
            PodLogStreamer podLogStreamer, MinipaasProperties props, AppDeletion deletion) {
        this.service = service;
        this.deletion = deletion;
        this.runtime = runtime;
        this.podLogs = podLogs;
        this.podLogStreamer = podLogStreamer;
        this.props = props;
    }

    @PostMapping
    public ResponseEntity<AppResponse> register(@Valid @RequestBody CreateAppRequest request) {
        App app = service.register(request);
        // brand new: nothing deployed under this name (a delete removes the k8s objects first)
        return ResponseEntity.created(URI.create("/api/apps/" + app.getName()))
                .body(toResponse(app, AppRuntime.notDeployed()));
    }

    /** One k3s query for all apps; if k3s is down, every app is UNKNOWN (or BUILDING). */
    @GetMapping
    public List<AppResponse> list() {
        List<App> apps = service.list();
        Map<String, AppRuntime> all;
        AppRuntime fallback = AppRuntime.notDeployed();
        try {
            all = runtime.statusOfAll();
        } catch (KubernetesUnreachableException e) {
            all = Map.of();
            fallback = AppRuntime.unreachable(e.getMessage());
        }
        AppRuntime missing = fallback;
        Map<String, AppRuntime> found = all;
        return apps.stream().map(a -> toResponse(a, found.getOrDefault(a.getName(), missing))).toList();
    }

    @GetMapping("/{name}")
    public AppResponse get(@PathVariable String name) {
        App app = service.get(name);
        return toResponse(app, runtime.status(app.getName()));
    }

    /**
     * The last {@code tail} lines of the app's container log, as text. {@code previous=true}:
     * from the container's last run before it crashed. The pod is named in {@value #POD_HEADER}.
     */
    @GetMapping(value = "/{name}/logs", params = "follow!=true", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> podLog(@PathVariable String name,
            @RequestParam(defaultValue = "200") int tail,
            @RequestParam(defaultValue = "false") boolean previous) {
        App app = service.get(name);
        PodLogService.Tail log = podLogs.tail(app.getName(), checkTail(tail), previous);
        return ResponseEntity.ok().header(POD_HEADER, log.pod().name()).body(log.log());
    }

    /** The last {@code tail} lines, then live, as Server-Sent Events (see {@link PodLogStreamer}). */
    @GetMapping(value = "/{name}/logs", params = "follow=true", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter followPodLog(@PathVariable String name,
            @RequestParam(defaultValue = "200") int tail,
            @RequestParam(defaultValue = "false") boolean previous) {
        if (previous) {
            throw new InvalidParameterException("previous", "can't be combined with follow=true");
        }
        App app = service.get(name);
        return podLogStreamer.follow(app.getName(), checkTail(tail));
    }

    private static int checkTail(int tail) {
        if (tail < 1 || tail > PodLogService.MAX_TAIL) {
            throw new InvalidParameterException("tail", "must be between 1 and " + PodLogService.MAX_TAIL);
        }
        return tail;
    }

    /**
     * Deletes the app completely (k3s objects, builds, logs, local images): 204; 409 while a
     * build is queued or running; 503 if k3s can't be reached (then nothing is deleted).
     */
    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name) {
        deletion.delete(name);
        return ResponseEntity.noContent().build();
    }

    private AppResponse toResponse(App app, AppRuntime rt) {
        Optional<Build> latest = service.latestBuild(app);
        return AppResponse.from(app, props.appUrl(app.getName()), AppService.status(latest, rt),
                latest.map(BuildResponse::from).orElse(null), rt);
    }
}
