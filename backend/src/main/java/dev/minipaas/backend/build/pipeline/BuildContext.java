package dev.minipaas.backend.build.pipeline;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Everything one build needs and produces. Inputs are a snapshot of the app taken when the
 * build was queued, so editing the app later doesn't change a running build.
 */
public final class BuildContext {

    private final long buildId;
    private final String appName;
    private final String gitUrl;
    private final String subfolder;
    private final int port;
    private final Path workspace;
    private final Consumer<String> output;

    private String commitSha;
    private Path sourceDir;
    private Path dockerfile;
    private boolean usesTemplate;
    private boolean maven;
    private String image;

    /**
     * @param workspace private folder for this build; deleted when the pipeline ends
     * @param output    receives every log line (process output and MiniPaaS messages)
     */
    public BuildContext(long buildId, String appName, String gitUrl, String subfolder, int port, Path workspace,
            Consumer<String> output) {
        this.buildId = buildId;
        this.appName = appName;
        this.gitUrl = gitUrl;
        this.subfolder = subfolder;
        this.port = port;
        this.workspace = workspace;
        this.output = output;
    }

    /** A line of process output, passed through unchanged. */
    public void output(String line) {
        output.accept(line);
    }

    /** A MiniPaaS message, prefixed so it stands out from tool output. */
    public void info(String message) {
        output.accept("[minipaas] " + message);
    }

    public long buildId() { return buildId; }
    public String appName() { return appName; }
    public String gitUrl() { return gitUrl; }
    public String subfolder() { return subfolder; }
    public int port() { return port; }
    public Path workspace() { return workspace; }
    /** Where the repository is cloned to. */
    public Path cloneDir() { return workspace.resolve("src"); }

    public String commitSha() { return commitSha; }
    void setCommitSha(String commitSha) { this.commitSha = commitSha; }

    /** The app folder inside the clone (real path). */
    public Path sourceDir() { return sourceDir; }
    void setSourceDir(Path sourceDir) { this.sourceDir = sourceDir; }

    public Path dockerfile() { return dockerfile; }
    void setDockerfile(Path dockerfile, boolean usesTemplate) {
        this.dockerfile = dockerfile;
        this.usesTemplate = usesTemplate;
    }

    /** True if the MiniPaaS Maven template is used instead of a Dockerfile from the repo. */
    public boolean usesTemplate() { return usesTemplate; }

    /** True if the app folder has a pom.xml. */
    public boolean isMaven() { return maven; }
    void setMaven(boolean maven) { this.maven = maven; }

    /** Image reference, e.g. localhost:5000/demo:b42; set by the build step. */
    public String image() { return image; }
    void setImage(String image) { this.image = image; }
}
