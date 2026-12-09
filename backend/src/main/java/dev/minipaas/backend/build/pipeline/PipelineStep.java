package dev.minipaas.backend.build.pipeline;

import dev.minipaas.backend.build.BuildStep;

/** One phase of the deploy pipeline. Must react to thread interruption (= build cancelled). */
public interface PipelineStep {

    BuildStep step();

    void execute(BuildContext ctx) throws StepFailedException, InterruptedException;
}
