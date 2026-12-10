package dev.minipaas.backend.app;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import dev.minipaas.backend.app.dto.CreateAppRequest;

/**
 * Checks and normalizes user input for an app. Collects all problems at once and throws
 * {@link InvalidAppException} with a field → message map.
 */
@Component
public class AppValidator {

    public static final int MAX_NAME_LENGTH = 32;
    public static final int DEFAULT_PORT = 8080;

    /** DNS-1035 label: lowercase letters, digits, '-'; starts with a letter; doesn't end with '-'. */
    private static final Pattern NAME = Pattern.compile("^[a-z]([a-z0-9-]{0," + (MAX_NAME_LENGTH - 2) + "}[a-z0-9])?$");

    /** Hostnames MiniPaaS (or a future dashboard) needs for itself. */
    static final Set<String> RESERVED_NAMES =
            Set.of("minipaas", "dashboard", "api", "registry", "traefik", "kubernetes", "localhost", "www");

    /** Validated, normalized input. */
    public record ValidApp(String name, String gitUrl, String subfolder, int port) {
    }

    public ValidApp validate(CreateAppRequest request) {
        Map<String, String> errors = new LinkedHashMap<>();
        String name = checkName(request.name(), errors);
        String gitUrl = checkGitUrl(request.gitUrl(), errors);
        String subfolder = checkSubfolder(request.subfolder(), errors);
        int port = checkPort(request.port(), errors);
        if (!errors.isEmpty()) {
            throw new InvalidAppException(errors);
        }
        return new ValidApp(name, gitUrl, subfolder, port);
    }

    private static int checkPort(Integer raw, Map<String, String> errors) {
        if (raw == null) {
            return DEFAULT_PORT;
        }
        if (raw < 1 || raw > 65535) {
            errors.put("port", "must be between 1 and 65535");
        }
        return raw;
    }

    private String checkName(String raw, Map<String, String> errors) {
        String name = raw == null ? "" : raw.strip();
        if (!NAME.matcher(name).matches()) {
            errors.put("name", "must be 1-" + MAX_NAME_LENGTH + " lowercase letters, digits or '-', "
                    + "start with a letter and not end with '-'");
        } else if (RESERVED_NAMES.contains(name)) {
            errors.put("name", "'" + name + "' is reserved");
        }
        return name;
    }

    private String checkGitUrl(String raw, Map<String, String> errors) {
        String url = raw == null ? "" : raw.strip();
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            errors.put("gitUrl", "is not a valid URL");
            return url;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        switch (scheme) {
            case "https" -> {
                if (uri.getHost() == null || uri.getPath() == null || uri.getPath().isEmpty()) {
                    errors.put("gitUrl", "must look like https://host/owner/repo.git");
                } else if (uri.getRawUserInfo() != null) {
                    // would be stored in plain text in the DB and printed in build logs
                    errors.put("gitUrl", "must not contain credentials");
                }
            }
            case "file" -> {
                if (uri.getAuthority() != null || uri.getPath() == null || !uri.getPath().startsWith("/")) {
                    errors.put("gitUrl", "must look like file:///absolute/path/to/repo");
                }
            }
            default -> errors.put("gitUrl", "only https:// and file:/// URLs are supported");
        }
        return url;
    }

    private String checkSubfolder(String raw, Map<String, String> errors) {
        if (raw == null || raw.isBlank()) {
            return ".";
        }
        String value = raw.strip();
        if (value.contains("\\")) {
            errors.put("subfolder", "use '/' as separator");
            return value;
        }
        Path path;
        try {
            path = Path.of(value).normalize();
        } catch (InvalidPathException e) {
            errors.put("subfolder", "is not a valid path");
            return value;
        }
        if (path.isAbsolute() || path.startsWith("..")) {
            errors.put("subfolder", "must be a relative path inside the repository");
            return value;
        }
        String normalized = path.toString();
        if (normalized.length() > 255) {
            errors.put("subfolder", "is too long");
        }
        return normalized.isEmpty() ? "." : normalized;
    }
}
