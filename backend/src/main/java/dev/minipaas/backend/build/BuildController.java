package dev.minipaas.backend.build;

import java.net.URI;
import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.minipaas.backend.build.dto.BuildResponse;
import dev.minipaas.backend.build.log.BuildLogHub;
import dev.minipaas.backend.build.log.NoSuchBuildLogException;

@RestController
public class BuildController {

    private final BuildService builds;
    private final BuildLogHub logs;

    public BuildController(BuildService builds, BuildLogHub logs) {
        this.builds = builds;
        this.logs = logs;
    }

    /** Queues a deploy; 202 Accepted, the build runs asynchronously. */
    @PostMapping("/api/apps/{name}/deploy")
    public ResponseEntity<BuildResponse> deploy(@PathVariable String name) {
        Build build = builds.enqueue(name);
        return ResponseEntity.accepted()
                .location(URI.create("/api/builds/" + build.getId()))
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

    /** The build log so far, as plain text (the live SSE stream comes in stage 6). */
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
