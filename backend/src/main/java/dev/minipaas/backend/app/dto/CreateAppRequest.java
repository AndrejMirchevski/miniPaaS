package dev.minipaas.backend.app.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * Body of {@code POST /api/apps}. Format rules (name pattern, URL scheme, subfolder) are
 * checked by {@link dev.minipaas.backend.app.AppValidator}.
 *
 * @param subfolder optional, default "." (repo root)
 * @param port      optional, default 8080
 */
public record CreateAppRequest(
        @NotBlank String name,
        @NotBlank String gitUrl,
        String subfolder,
        @Min(1) @Max(65535) Integer port) {
}
