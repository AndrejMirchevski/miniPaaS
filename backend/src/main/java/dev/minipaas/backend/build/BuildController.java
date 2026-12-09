package dev.minipaas.backend.build;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.minipaas.backend.build.dto.BuildResponse;
import dev.minipaas.backend.build.log.BuildLogHub;
import dev.minipaas.backend.build.log.NoSuchBuildLogException;

@RestController
public class BuildController {

    private final BuildService builds;
    private final BuildLogHub logs;
    private final BuildLogStreamer streamer;
    private final BuildWorker worker;

    /** How long a cancel request waits for a running build to stop before answering 202. */
    static final Duration CANCEL_WAIT = Duration.ofSeconds(10);

    public BuildController(BuildService builds, BuildLogHub logs, BuildLogStreamer streamer, BuildWorker worker) {
        this.builds = builds;
        this.logs = logs;
        this.streamer = streamer;
        this.worker = worker;
    }

    /** Queues a deploy; 202 Accepted, the build runs asynchronously. */
    @PostMapping("/api/apps/{name}/deploy")
    public ResponseEntity<BuildResponse> deploy(@PathVariable String name) {
        Build build = builds.enqueue(name);
        return ResponseEntity.accepted()
                .location(URI.create("/api/builds/" + build.getId()))
                .body(BuildResponse.from(build));
    }

    /**
     * Cancels a queued or running build: 200 with the finished build (normally CANCELLED;
     * a build that finished by itself meanwhile keeps its result), 202 if it is still stopping
     * after {@link #CANCEL_WAIT}, 409 if it had already finished.
     */
    @PostMapping("/api/builds/{id}/cancel")
    public ResponseEntity<BuildResponse> cancel(@PathVariable long id) {
        Build build = worker.cancel(id, CANCEL_WAIT);
        return ResponseEntity.status(build.getStatus().isActive() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(BuildResponse.from(build));
    }

    @GetMapping("/api/apps/{name}/builds")
    public List<BuildResponse> history(@PathVariable String name) {
        return builds.history(name).stream().map(BuildResponse::from).toList();
    }

    @GetMapping("/api/builds/{id}")
    public BuildResponse get(@PathVariable long id) {
        return BuildResponse.from(builds.get(id));
    }

    /**
     * Live build log as Server-Sent Events (see {@link BuildLogStreamer}). Resumes after line N
     * with the {@code Last-Event-ID} header (sent by EventSource on reconnect) or {@code ?from=N}.
     */
    @GetMapping(value = "/api/builds/{id}/logs", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter logStream(@PathVariable long id,
            @RequestHeader(value = "Last-Event-ID", required = false) Long lastEventId,
            @RequestParam(value = "from", required = false) Long from) {
        Build build = builds.get(id); // 404 before the stream starts
        long after = lastEventId != null ? lastEventId : from != null ? from : 0;
        return streamer.stream(build, Math.max(0, after));
    }

    /** The build log so far, as plain text. */
    @GetMapping(value = "/api/builds/{id}/log", produces = MediaType.TEXT_PLAIN_VALUE)
    public String log(@PathVariable long id) {
        builds.get(id); // 404 for unknown builds
        try {
            return String.join("\n", logs.lines(id)) + "\n";
        } catch (NoSuchBuildLogException e) {
            return ""; // queued, not started yet
        }
    }
}
