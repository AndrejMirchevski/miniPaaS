package dev.minipaas.backend.app.dto;

import java.time.Instant;

import dev.minipaas.backend.app.App;
import dev.minipaas.backend.app.AppStatus;
import dev.minipaas.backend.build.dto.BuildResponse;
import dev.minipaas.backend.k8s.AppRuntime;

public record AppResponse(
        String name,
        String gitUrl,
        String subfolder,
        int port,
        String url,
        AppStatus status,
        Instant createdAt,
        BuildResponse lastBuild,
        AppRuntime runtime) {

    public static AppResponse from(App app, String url, AppStatus status, BuildResponse lastBuild,
            AppRuntime runtime) {
        return new AppResponse(app.getName(), app.getGitUrl(), app.getSubfolder(), app.getPort(), url, status,
                app.getCreatedAt(), lastBuild, runtime);
    }
}
