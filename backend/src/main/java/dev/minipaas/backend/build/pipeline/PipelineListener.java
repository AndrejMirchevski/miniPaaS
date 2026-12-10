package dev.minipaas.backend.build.pipeline;

import dev.minipaas.backend.build.BuildStep;

/** Progress of a pipeline run, so the build's record can follow it. Called on the build thread. */
@FunctionalInterface
public interface PipelineListener {

    /**
     * Before the step runs.
     *
     * @throws InterruptedException the build was cancelled; the step must not start
     */
    void stepStarted(BuildStep step) throws InterruptedException;

    /** After the step succeeded; its results are in the {@link BuildContext}. */
    default void stepSucceeded(BuildStep step, BuildContext ctx) {
    }
}
