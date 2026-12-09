package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.commit;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.context;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.props;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.minipaas.backend.build.BuildStep;

class GitCloneStepTest {

    @TempDir
    Path tmp;

    private final List<String> log = new ArrayList<>();

    private GitCloneStep step() {
        return new GitCloneStep(new SourceLocator(), props(tmp, tmp.resolve("data"), tmp.resolve("m2")));
    }

    private BuildContext ctx(String url, String subfolder) throws Exception {
        Path ws = tmp.resolve("ws");
        Files.createDirectories(ws);
        return context(1, "demo", url, subfolder, ws, log);
    }

    @Test
    void shallowClonesLatestCommitAndLocatesTheApp() throws Exception {
        Path repo = tmp.resolve("repo");
        commit(repo, Map.of("app/pom.xml", "<project/>", "app/Dockerfile", "FROM scratch\n"), "first");
        RevCommit latest = commit(repo, Map.of("README.md", "hi"), "second commit");

        BuildContext ctx = ctx(repo.toUri().toString(), "app");
        step().execute(ctx);

        assertThat(ctx.commitSha()).isEqualTo(latest.name());
        assertThat(ctx.sourceDir()).isEqualTo(ctx.cloneDir().toRealPath().resolve("app"));
        assertThat(ctx.dockerfile().getFileName().toString()).isEqualTo("Dockerfile");
        assertThat(ctx.isMaven()).isTrue();
        try (Git clone = Git.open(ctx.cloneDir().toFile())) {
            assertThat(clone.log().call()).hasSize(1); // depth 1
        }
        assertThat(Files.exists(ctx.cloneDir().resolve(".git/shallow"))).isTrue();
        assertThat(log).anyMatch(l -> l.contains("Cloned commit " + latest.abbreviate(7).name() + ": second commit"));
    }

    @Test
    void unknownRepositoryFails() throws Exception {
        BuildContext ctx = ctx(tmp.resolve("does-not-exist").toUri().toString(), ".");
        assertThatThrownBy(() -> step().execute(ctx))
                .isInstanceOfSatisfying(StepFailedException.class, e -> {
                    assertThat(e.step()).isEqualTo(BuildStep.CLONE);
                    assertThat(e.getMessage()).startsWith("git clone failed");
                });
    }

    @Test
    void repositoryWithoutCommitsFails() throws Exception {
        Path repo = tmp.resolve("empty");
        Git.init().setDirectory(repo.toFile()).call().close();
        BuildContext ctx = ctx(repo.toUri().toString(), ".");
        assertThatThrownBy(() -> step().execute(ctx)).isInstanceOf(StepFailedException.class);
    }

    @Test
    void missingSubfolderFailsAfterClone() throws Exception {
        Path repo = tmp.resolve("repo");
        commit(repo, Map.of("Dockerfile", "FROM scratch\n"), "init");
        BuildContext ctx = ctx(repo.toUri().toString(), "nope");
        assertThatThrownBy(() -> step().execute(ctx))
                .isInstanceOf(StepFailedException.class)
                .hasMessage("subfolder 'nope' not found in the repository");
    }
}
