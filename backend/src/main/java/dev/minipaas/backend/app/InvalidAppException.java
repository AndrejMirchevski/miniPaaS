package dev.minipaas.backend.app;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Invalid app input; {@link #errors()} maps field name → message. */
public class InvalidAppException extends RuntimeException {

    private final Map<String, String> errors;

    public InvalidAppException(Map<String, String> errors) {
        super("Invalid app: " + errors);
        this.errors = Collections.unmodifiableMap(new LinkedHashMap<>(errors)); // keeps field order
    }

    public Map<String, String> errors() {
        return errors;
    }
}
