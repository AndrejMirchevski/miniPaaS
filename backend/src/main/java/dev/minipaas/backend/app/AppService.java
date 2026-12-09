package dev.minipaas.backend.app;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.minipaas.backend.app.AppValidator.ValidApp;
import dev.minipaas.backend.app.dto.CreateAppRequest;
import dev.minipaas.backend.build.Build;
import dev.minipaas.backend.build.BuildRepository;
import dev.minipaas.backend.build.BuildStatus;

@Service
@Transactional(readOnly = true)
public class AppService {

    private final AppRepository apps;
    private final BuildRepository builds;
    private final AppValidator validator;
    private final Clock clock;

    public AppService(AppRepository apps, BuildRepository builds, AppValidator validator, Clock clock) {
        this.apps = apps;
        this.builds = builds;
        this.validator = validator;
        this.clock = clock;
    }

    @Transactional
    public App register(CreateAppRequest request) {
        ValidApp input = validator.validate(request);
        if (apps.existsByName(input.name())) {
            throw new AppAlreadyExistsException(input.name());
        }
        try {
            // flush now, so a concurrent duplicate hits the unique constraint inside this method
            return apps.saveAndFlush(new App(input.name(), input.gitUrl(), input.subfolder(), input.port(),
                    // DB stores microseconds; truncate so the response matches what a reload returns
                    Instant.now(clock).truncatedTo(ChronoUnit.MICROS)));
        } catch (DataIntegrityViolationException e) {
            throw new AppAlreadyExistsException(input.name());
        }
    }

    public List<App> list() {
        return apps.findAllByOrderByNameAsc();
    }

    public App get(String name) {
        return apps.findByName(name).orElseThrow(() -> new AppNotFoundException(name));
    }

    /**
     * Deletes the app and its build history; refused while a build is queued or running.
     * Kubernetes resources and log files are removed in stage 9.
     */
    @Transactional
    public void delete(String name) {
        App app = get(name);
        if (builds.existsByAppAndStatusIn(app, EnumSet.of(BuildStatus.QUEUED, BuildStatus.RUNNING))) {
            throw new AppBusyException(name);
        }
        builds.deleteByApp(app);
        apps.delete(app);
    }

    public Optional<Build> latestBuild(App app) {
        return builds.findFirstByAppOrderByIdDesc(app);
    }

    /**
     * From the latest build for now; stage 8 adds the Deployment's readiness on k3s.
     * Until stage 7 deploys anything, a successful build only means "image pushed".
     */
    public AppStatus status(App app, Optional<Build> latest) {
        return latest.map(b -> switch (b.getStatus()) {
            case QUEUED, RUNNING -> AppStatus.BUILDING;
            case FAILED -> AppStatus.FAILED;
            case SUCCEEDED, CANCELLED -> AppStatus.NOT_DEPLOYED;
        }).orElse(AppStatus.NOT_DEPLOYED);
    }
}
