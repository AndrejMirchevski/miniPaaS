package dev.minipaas.backend.build;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.CommandFailedException;
import dev.minipaas.backend.process.ProcessRunner;

/**
 * The app images every build leaves in the local Docker daemon ({@code <registry>/<app>:b<id>}).
 * The copies in the registry stay: deleting there needs {@code REGISTRY_STORAGE_DELETE_ENABLED}.
 */
@Component
public class LocalImages {

    private static final Logger log = LoggerFactory.getLogger(LocalImages.class);
    static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final ProcessRunner runner;
    private final MinipaasProperties props;

    public LocalImages(ProcessRunner runner, MinipaasProperties props) {
        this.runner = runner;
        this.props = props;
    }

    /**
     * Best effort: removes the app's tags (repository {@code <registry>/<app>} and label
     * {@code minipaas.app=<app>}, both set by the build). An image a container still uses stays.
     * Never throws; returns the tags it tried to remove.
     */
    public List<String> remove(String app) {
        List<String> tags = new ArrayList<>();
        try {
            runner.run(Command.of(TIMEOUT, "docker", "images",
                    "--filter", "reference=" + props.registry() + "/" + app + ":*",
                    "--filter", "label=minipaas.app=" + app,
                    "--format", "{{.Repository}}:{{.Tag}}"), tags::add);
            tags.removeIf(t -> t.isBlank() || t.endsWith(":<none>"));
            if (tags.isEmpty()) {
                return tags;
            }
            List<String> args = new ArrayList<>(List.of("docker", "image", "rm"));
            args.addAll(tags);
            runner.run(new Command(args, null, Map.of(), TIMEOUT), line -> log.debug("docker: {}", line));
            log.info("removed {} local image tag(s) of '{}'", tags.size(), app);
        } catch (CommandFailedException e) {
            log.warn("could not remove all local images of '{}': {}", app, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return tags;
    }
}
