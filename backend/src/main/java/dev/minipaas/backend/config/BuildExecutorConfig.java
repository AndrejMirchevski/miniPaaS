package dev.minipaas.backend.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * One thread for all builds: builds run strictly one at a time, the rest wait in order.
 * On shutdown the running build is interrupted (→ CANCELLED) instead of blocking the stop.
 */
@Configuration
public class BuildExecutorConfig {

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService buildExecutor() {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().name("build-worker").factory());
    }
}
