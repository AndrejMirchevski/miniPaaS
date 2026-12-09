package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.commit;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.connectivity;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.props;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.ProcessRunner;

/**
 * Real end-to-end pipeline run: JGit clone → Maven warm-up → docker build → push to localhost:5000.
 * Needs Docker + buildx, the registry, ~/minipaas/m2-repo and a committed ~/minipaas repo.
 * Run with: mvn verify -Dtest.excludedGroups= -Dgroups=docker
 */
@Tag("docker")
@Timeout(600)
class DockerPipelineTest {

    static final Path HOME = Path.of(System.getProperty("user.home"), "minipaas");
    static final ProcessRunner RUNNER = new ProcessRunner();

    @TempDir
    Path tmp;

    final List<String> log = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void requireEnvironment() throws Exception {
        RUNNER.run(Command.of(Duration.ofSeconds(20), "docker", "buildx", "version"), l -> { });
        assertThat(registryTags("does-not-matter")).as("registry at localhost:5000 must answer").isNotNull();
        assertThat(HOME.resolve("m2-repo")).as("Maven cache").isDirectory();
        assertThat(HOME.resolve(".git")).as("~/minipaas must be a git repo").isDirectory();
    }

    private DeployPipeline pipeline(MinipaasProperties props, boolean online) {
        // no DEPLOY step: that one needs k3s and is covered by KubeDeployerTest (tag "k8s")
        return new DeployPipeline(List.of(new GitCloneStep(new SourceLocator(), props),
                new MavenWarmStep(RUNNER, connectivity(online), props),
                new ImageBuildStep(RUNNER, props), new ImagePushStep(RUNNER, props)));
    }

    private static long uniqueBuildId() {
        return System.currentTimeMillis() % 100_000_000L;
    }

    @Test
    void buildsAndPushesDemoAppFromTheMinipaasRepo() throws Exception {
        MinipaasProperties props = props(HOME, tmp.resolve("data"), HOME.resolve("m2-repo"));
        long id = uniqueBuildId();
        Path ws = props.workDir().resolve(Long.toString(id));
        BuildContext ctx = new BuildContext(id, "pipeline-it", "file://" + HOME, "demo-app", 8080, ws, log::add);
        List<BuildStep> steps = new ArrayList<>();

        boolean online = new ConnectivityCheck().isOnline();
        pipeline(props, online).run(ctx, steps::add);

        String head;
        try (Git git = Git.open(HOME.toFile())) {
            head = git.getRepository().resolve("HEAD").name();
        }
        assertThat(steps).containsExactly(BuildStep.CLONE, BuildStep.WARM, BuildStep.BUILD, BuildStep.PUSH);
        assertThat(ctx.commitSha()).isEqualTo(head);
        assertThat(ctx.image()).isEqualTo("localhost:5000/pipeline-it:b" + id);
        assertThat(log).anyMatch(l -> l.contains("Using the Dockerfile from the repository"));
        assertThat(log).anyMatch(l -> l.contains("BUILD SUCCESS"));
        assertThat(log).anyMatch(l -> l.contains(online ? "Online: warming the Maven cache" : "Offline: skipping"));
        assertThat(registryTags("pipeline-it")).contains("\"b" + id + "\"");
        assertThat(Files.exists(ws)).as("workspace deleted").isFalse();
    }

    @Test
    void pomWithoutDockerfileUsesTheTemplateAndRunsOfflineFromTheCache() throws Exception {
        Path repo = tmp.resolve("repo");
        Path demo = HOME.resolve("demo-app");
        commit(repo, Map.of(
                "pom.xml", Files.readString(demo.resolve("pom.xml")),
                "src/main/java/dev/minipaas/demo/DemoApplication.java",
                Files.readString(demo.resolve("src/main/java/dev/minipaas/demo/DemoApplication.java"))),
                "pom only, no Dockerfile");
        MinipaasProperties props = props(HOME, tmp.resolve("data"), HOME.resolve("m2-repo"));
        long id = uniqueBuildId() + 1;
        BuildContext ctx = new BuildContext(id, "pipeline-it-template", repo.toUri().toString(), ".", 8080,
                props.workDir().resolve(Long.toString(id)), log::add);

        pipeline(props, false).run(ctx, s -> { });

        assertThat(log).anyMatch(l -> l.contains("Offline: skipping the Maven cache warm-up"));
        assertThat(log).anyMatch(l -> l.contains("using the MiniPaaS Maven template"));
        assertThat(registryTags("pipeline-it-template")).contains("\"b" + id + "\"");

        // the image must start the right jar: run Spring without the web server, so it exits
        List<String> out = new ArrayList<>();
        RUNNER.run(Command.of(Duration.ofMinutes(2), "docker", "run", "--rm", ctx.image(),
                "--spring.main.web-application-type=none"), out::add);
        assertThat(out).anyMatch(l -> l.contains("Started DemoApplication"));
    }

    /** Tag list JSON of a repository in the local registry, or "" if it has none. */
    private static String registryTags(String repository) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:5000/v2/" + repository + "/tags/list")).build(),
                    HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? r.body() : "";
        }
    }
}
