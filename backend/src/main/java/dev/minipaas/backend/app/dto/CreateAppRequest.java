package dev.minipaas.backend.app.dto;


/**
 * Body of {@code POST /api/apps}. All rules (required fields, name pattern, URL scheme, subfolder,
 * port range) are checked by {@link dev.minipaas.backend.app.AppValidator}, so every invalid field
 * is reported in one answer (bean validation would stop before the other checks run).
 *
 * @param subfolder optional, default "." (repo root)
 * @param port      optional, default 8080
 */
public record CreateAppRequest(
        String name,
        String gitUrl,
        String subfolder,
        Integer port) {
}
