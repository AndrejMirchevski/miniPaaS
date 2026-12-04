package dev.minipaas.backend.app;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.minipaas.backend.app.AppValidator.ValidApp;
import dev.minipaas.backend.app.dto.CreateAppRequest;

@Service
@Transactional(readOnly = true)
public class AppService {

    private final AppRepository apps;
    private final AppValidator validator;
    private final Clock clock;

    public AppService(AppRepository apps, AppValidator validator, Clock clock) {
        this.apps = apps;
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

    /** Stage 2: database only. Kubernetes resources and build files follow in stage 9. */
    @Transactional
    public void delete(String name) {
        apps.delete(get(name));
    }

    /** Until builds exist (stage 5) every app is {@link AppStatus#NOT_DEPLOYED}. */
    public AppStatus status(App app) {
        return AppStatus.NOT_DEPLOYED;
    }
}
