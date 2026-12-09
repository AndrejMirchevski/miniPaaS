package dev.minipaas.backend.config;

import java.nio.file.Path;
import java.time.Duration;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * All MiniPaaS settings, bound from {@code minipaas.*} in application.yml.
 * Every value can be overridden by an environment variable, e.g. {@code MINIPAAS_HOME},
 * {@code MINIPAAS_REGISTRY}.
 *
 * @param home          MiniPaaS root folder (default {@code ~/minipaas})
 * @param dataDir       H2 database, build logs and build workspaces
 * @param m2Repo        pre-warmed Maven repository, passed to builds as {@code --build-context m2=...}
 * @param registry      registry that images are pushed to and k3s pulls from
 * @param namespace     Kubernetes namespace for all apps
 * @param domain        apps are served at {@code http://<app>.<domain>}
 * @param mavenImage    image used to warm the Maven cache (must match the Dockerfile's build stage)
 * @param buildTimeout  maximum duration of one build (clone → push)
 * @param deployTimeout how long to wait for a rollout to become ready
 * @param sseHeartbeat  interval of keep-alive comments on idle log streams; also how quickly
 *                      a disconnected client of an idle build is noticed
 */
@Validated
@ConfigurationProperties("minipaas")
public record MinipaasProperties(
        @NotNull Path home,
        @NotNull Path dataDir,
        @NotNull Path m2Repo,
        @NotBlank String registry,
        @NotBlank String namespace,
        @NotBlank String domain,
        @NotBlank String mavenImage,
        @NotNull Duration buildTimeout,
        @NotNull Duration deployTimeout,
        @NotNull Duration sseHeartbeat) {

    /** Per-build clone folders: {@code <dataDir>/work/<buildId>}. */
    public Path workDir() {
        return dataDir.resolve("work");
    }

    /** Build logs: {@code <dataDir>/builds/<buildId>.log}. */
    public Path buildLogDir() {
        return dataDir.resolve("builds");
    }

    /** Public URL of an app, e.g. {@code http://demo.localhost}. */
    public String appUrl(String appName) {
        return "http://" + appName + "." + domain;
    }

    /** Image reference for a build, e.g. {@code localhost:5000/demo:b42}. */
    public String imageFor(String appName, long buildId) {
        return registry + "/" + appName + ":b" + buildId;
    }
}
