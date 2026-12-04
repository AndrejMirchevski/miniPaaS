package dev.minipaas.backend.app.dto;

import java.time.Instant;

import dev.minipaas.backend.app.App;
import dev.minipaas.backend.app.AppStatus;

public record AppResponse(
        String name,
        String gitUrl,
        String subfolder,
        int port,
        String url,
        AppStatus status,
        Instant createdAt) {

    public static AppResponse from(App app, String url, AppStatus status) {
        return new AppResponse(app.getName(), app.getGitUrl(), app.getSubfolder(), app.getPort(), url, status,
                app.getCreatedAt());
    }
}
