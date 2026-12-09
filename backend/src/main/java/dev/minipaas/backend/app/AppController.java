package dev.minipaas.backend.app;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.minipaas.backend.app.dto.AppResponse;
import dev.minipaas.backend.app.dto.CreateAppRequest;
import dev.minipaas.backend.build.Build;
import dev.minipaas.backend.build.dto.BuildResponse;
import dev.minipaas.backend.config.MinipaasProperties;

@RestController
@RequestMapping("/api/apps")
public class AppController {

    private final AppService service;
    private final MinipaasProperties props;

    public AppController(AppService service, MinipaasProperties props) {
        this.service = service;
        this.props = props;
    }

    @PostMapping
    public ResponseEntity<AppResponse> register(@Valid @RequestBody CreateAppRequest request) {
        App app = service.register(request);
        return ResponseEntity.created(URI.create("/api/apps/" + app.getName())).body(toResponse(app));
    }

    @GetMapping
    public List<AppResponse> list() {
        return service.list().stream().map(this::toResponse).toList();
    }

    @GetMapping("/{name}")
    public AppResponse get(@PathVariable String name) {
        return toResponse(service.get(name));
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name) {
        service.delete(name);
        return ResponseEntity.noContent().build();
    }

    private AppResponse toResponse(App app) {
        Optional<Build> latest = service.latestBuild(app);
        return AppResponse.from(app, props.appUrl(app.getName()), service.status(app, latest),
                latest.map(BuildResponse::from).orElse(null));
    }
}
