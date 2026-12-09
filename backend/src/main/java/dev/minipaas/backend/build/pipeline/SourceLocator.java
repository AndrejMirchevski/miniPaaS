package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;

/**
 * Finds the app folder inside the clone and decides how to build it: the repo's own
 * Dockerfile, or the MiniPaaS Maven template if there is only a pom.xml.
 */
@Component
public class SourceLocator {

    static final String TEMPLATE = "templates/Dockerfile.maven";
    static final String TEMPLATE_FILE = "Dockerfile.minipaas";

    public void locate(BuildContext ctx) throws StepFailedException {
        Path root = ctx.cloneDir();
        String sub = ctx.subfolder();
        try {
            Path dir = root.resolve(sub).normalize();
            if (!dir.startsWith(root) || !Files.isDirectory(dir)) {
                throw fail("subfolder '" + sub + "' not found in the repository");
            }
            // Real paths: a symlink in the repo (e.g. demo-app -> /etc) must not lead outside the clone.
            Path realRoot = root.toRealPath();
            Path realDir = dir.toRealPath();
            if (!realDir.startsWith(realRoot)) {
                throw fail("subfolder '" + sub + "' points outside the repository");
            }
            ctx.setSourceDir(realDir);
            ctx.setMaven(Files.isRegularFile(realDir.resolve("pom.xml")));

            Path dockerfile = realDir.resolve("Dockerfile");
            if (Files.isRegularFile(dockerfile)) {
                if (!dockerfile.toRealPath().startsWith(realRoot)) {
                    throw fail("Dockerfile in '" + sub + "' points outside the repository");
                }
                ctx.setDockerfile(dockerfile, false);
                ctx.info("Using the Dockerfile from the repository (" + sub + "/Dockerfile)");
            } else if (ctx.isMaven()) {
                Path template = ctx.workspace().resolve(TEMPLATE_FILE); // outside the clone: source stays untouched
                try (InputStream in = new ClassPathResource(TEMPLATE).getInputStream()) {
                    Files.copy(in, template);
                }
                ctx.setDockerfile(template, true);
                ctx.info("No Dockerfile in '" + sub + "': using the MiniPaaS Maven template (Java 21)");
            } else {
                throw fail("no Dockerfile and no pom.xml in '" + sub + "': don't know how to build this app");
            }
        } catch (IOException e) {
            throw new StepFailedException(BuildStep.CLONE, "cannot read the cloned source: " + e.getMessage(), e);
        }
    }

    private static StepFailedException fail(String message) {
        return new StepFailedException(BuildStep.CLONE, message);
    }
}
