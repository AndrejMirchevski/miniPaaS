package dev.minipaas.backend.build.pipeline;

/** Lets tests outside this package simulate pipeline results. */
public final class PipelineTestAccess {

    private PipelineTestAccess() {
    }

    public static void setResult(BuildContext ctx, String commitSha, String image) {
        ctx.setCommitSha(commitSha);
        ctx.setImage(image);
    }
}
