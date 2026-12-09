package dev.minipaas.backend.build.dto;

import java.time.Duration;
import java.time.Instant;

import dev.minipaas.backend.build.Build;
import dev.minipaas.backend.build.BuildStatus;
import dev.minipaas.backend.build.BuildStep;

public record BuildResponse(
        long id,
        String app,
        BuildStatus status,
        BuildStep step,
        String gitUrl,
        String subfolder,
        String commitSha,
        String image,
        Instant queuedAt,
        Instant startedAt,
        Instant finishedAt,
        Long durationSeconds,
        String error) {

    public static BuildResponse from(Build b) {
        Long duration = b.getStartedAt() != null && b.getFinishedAt() != null
                ? Duration.between(b.getStartedAt(), b.getFinishedAt()).toSeconds()
                : null;
        return new BuildResponse(b.getId(), b.getApp().getName(), b.getStatus(), b.getStep(), b.getGitUrl(),
                b.getSubfolder(), b.getCommitSha(), b.getImage(), b.getQueuedAt(), b.getStartedAt(),
                b.getFinishedAt(), duration, b.getError());
    }
}
