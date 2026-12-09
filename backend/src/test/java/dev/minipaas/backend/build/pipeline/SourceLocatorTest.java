package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.context;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceLocatorTest {

    @TempDir
    Path ws;

    Path src;
    final List<String> log = new ArrayList<>();
    final SourceLocator locator = new SourceLocator();

    @BeforeEach
    void cloneDir() throws Exception {
        src = Files.createDirectories(ws.resolve("src"));
    }

    private BuildContext ctx(String subfolder) {
        return context(1, "demo", "file:///x", subfolder, ws, log);
    }

    @Test
    void usesDockerfileFromRepo() throws Exception {
        write(src.resolve("app/Dockerfile"), "FROM scratch\n");
        BuildContext ctx = ctx("app");
        locator.locate(ctx);
        assertThat(ctx.dockerfile()).isEqualTo(src.toRealPath().resolve("app/Dockerfile"));
        assertThat(ctx.usesTemplate()).isFalse();
        assertThat(ctx.isMaven()).isFalse();
    }

    @Test
    void repoRootWorks() throws Exception {
        write(src.resolve("Dockerfile"), "FROM scratch\n");
        BuildContext ctx = ctx(".");
        locator.locate(ctx);
        assertThat(ctx.sourceDir()).isEqualTo(src.toRealPath());
    }

    @Test
    void pomWithoutDockerfileUsesTemplateOutsideTheClone() throws Exception {
        write(src.resolve("pom.xml"), "<project/>");
        BuildContext ctx = ctx(".");
        locator.locate(ctx);
        assertThat(ctx.usesTemplate()).isTrue();
        assertThat(ctx.isMaven()).isTrue();
        assertThat(ctx.dockerfile()).isEqualTo(ws.resolve("Dockerfile.minipaas"));
        assertThat(Files.readString(ctx.dockerfile())).contains("MiniPaaS Maven template", "from=m2");
        assertThat(Files.exists(src.resolve("Dockerfile"))).isFalse(); // source untouched
        assertThat(log).anyMatch(l -> l.contains("using the MiniPaaS Maven template"));
    }

    @Test
    void neitherDockerfileNorPomFails() throws Exception {
        write(src.resolve("index.html"), "hi");
        assertThatThrownBy(() -> locator.locate(ctx(".")))
                .isInstanceOf(StepFailedException.class)
                .hasMessageContaining("no Dockerfile and no pom.xml");
    }

    @Test
    void subfolderThatIsAFileFails() throws Exception {
        write(src.resolve("app"), "not a folder");
        assertThatThrownBy(() -> locator.locate(ctx("app")))
                .hasMessage("subfolder 'app' not found in the repository");
    }

    @Test
    void symlinkedSubfolderPointingOutsideTheRepoIsRejected() throws Exception {
        Path outside = Files.createDirectories(ws.resolve("outside"));
        write(outside.resolve("Dockerfile"), "FROM scratch\n");
        Files.createSymbolicLink(src.resolve("app"), outside);
        assertThatThrownBy(() -> locator.locate(ctx("app")))
                .hasMessage("subfolder 'app' points outside the repository");
    }

    @Test
    void symlinkedDockerfilePointingOutsideTheRepoIsRejected() throws Exception {
        write(ws.resolve("secret/Dockerfile"), "FROM scratch\n");
        Files.createDirectories(src.resolve("app"));
        Files.createSymbolicLink(src.resolve("app/Dockerfile"), ws.resolve("secret/Dockerfile"));
        assertThatThrownBy(() -> locator.locate(ctx("app")))
                .hasMessage("Dockerfile in 'app' points outside the repository");
    }

    @Test
    void symlinkInsideTheRepoIsFine() throws Exception {
        write(src.resolve("real/Dockerfile"), "FROM scratch\n");
        Files.createSymbolicLink(src.resolve("app"), src.resolve("real"));
        BuildContext ctx = ctx("app");
        locator.locate(ctx);
        assertThat(ctx.sourceDir()).isEqualTo(src.toRealPath().resolve("real"));
    }
}
