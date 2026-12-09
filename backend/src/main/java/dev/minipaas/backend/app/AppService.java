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
import dev.minipaas.backend.k8s.AppRuntime;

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

    /** @throws AppBusyException a build of the app is queued or running */
    public void checkNotBusy(App app) {
        if (builds.existsByAppAndStatusIn(app, EnumSet.of(BuildStatus.QUEUED, BuildStatus.RUNNING))) {
            throw new AppBusyException(app.getName());
        }
    }

    /**
     * Deletes the app and its build history from the database; refused while a build is queued
     * or running (checked again here, in the deleting transaction). Kubernetes objects, log files
     * and images are removed by {@link AppDeletion}.
     *
     * @return the ids of the deleted builds
     */
    @Transactional
    public List<Long> delete(String name) {
        App app = get(name);
        checkNotBusy(app);
        List<Long> buildIds = builds.findIdsByApp(app);
        builds.deleteByApp(app);
        apps.delete(app);
        return buildIds;
    }

    public Optional<Build> latestBuild(App app) {
        return builds.findFirstByAppOrderByIdDesc(app);
    }

    /**
     * Merges the latest build with what k3s says, in this order:
     * <ol>
     * <li>a build is queued or running → BUILDING</li>
     * <li>k3s unreachable → UNKNOWN</li>
     * <li>a pod is ready → RUNNING (even if the latest build failed: the previous version serves)</li>
     * <li>the latest build failed → FAILED</li>
     * <li>otherwise k3s decides: NOT_DEPLOYED, STARTING or DOWN</li>
     * </ol>
     */
    public static AppStatus status(Optional<Build> latest, AppRuntime runtime) {
        if (latest.isPresent() && latest.get().getStatus().isActive()) {
            return AppStatus.BUILDING;
        }
        return switch (runtime.state()) {
            case UNREACHABLE -> AppStatus.UNKNOWN;
            case RUNNING -> AppStatus.RUNNING;
            default -> {
                if (latest.isPresent() && latest.get().getStatus() == BuildStatus.FAILED) {
                    yield AppStatus.FAILED;
                }
                yield switch (runtime.state()) {
                    case STARTING -> AppStatus.STARTING;
                    case DOWN -> AppStatus.DOWN;
                    default -> AppStatus.NOT_DEPLOYED;
                };
            }
        };
    }
}
