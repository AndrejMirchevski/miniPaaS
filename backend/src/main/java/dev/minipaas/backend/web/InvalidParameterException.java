package dev.minipaas.backend.web;

/** A request parameter is out of range; answered like a validation error (400, {@code errors}). */
public class InvalidParameterException extends RuntimeException {

    private final String parameter;

    public InvalidParameterException(String parameter, String message) {
        super(message);
        this.parameter = parameter;
    }

    public String parameter() {
        return parameter;
    }
}
