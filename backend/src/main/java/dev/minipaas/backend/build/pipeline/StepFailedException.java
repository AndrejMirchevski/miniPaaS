package dev.minipaas.backend.build.pipeline;

import dev.minipaas.backend.build.BuildStep;

/** A pipeline step failed; the message is meant for the user (shown in the dashboard). */
public class StepFailedException extends Exception {

    private final BuildStep step;

    public StepFailedException(BuildStep step, String message) {
        this(step, message, null);
    }

    public StepFailedException(BuildStep step, String message, Throwable cause) {
        super(message, cause);
        this.step = step;
    }

    public BuildStep step() {
        return step;
    }
}
