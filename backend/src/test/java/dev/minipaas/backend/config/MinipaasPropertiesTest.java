package dev.minipaas.backend.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class MinipaasPropertiesTest {

    @Autowired
    MinipaasProperties props;

    @Test
    void bindsDefaults() {
        Path home = Path.of(System.getProperty("user.home"), "minipaas");
        assertThat(props.home()).isEqualTo(home);
        assertThat(props.m2Repo()).isEqualTo(home.resolve("m2-repo"));
        assertThat(props.registry()).isEqualTo("localhost:5000");
        assertThat(props.namespace()).isEqualTo("minipaas");
        assertThat(props.mavenImage()).isEqualTo("maven:3-eclipse-temurin-21");
        assertThat(props.buildTimeout()).isEqualTo(Duration.ofMinutes(15));
        assertThat(props.deployTimeout()).isEqualTo(Duration.ofMinutes(3));
        assertThat(props.sseHeartbeat()).isEqualTo(Duration.ofMillis(200)); // test override of 15s
    }

    @Test
    void testProfileUsesThrowawayDataDir() {
        assertThat(props.dataDir().getParent()).isEqualTo(Path.of(System.getProperty("java.io.tmpdir")));
        assertThat(props.dataDir().getFileName().toString()).startsWith("minipaas-test-data-");
        assertThat(props.workDir()).isEqualTo(props.dataDir().resolve("work"));
        assertThat(props.buildLogDir()).isEqualTo(props.dataDir().resolve("builds"));
    }

    @Test
    void derivesUrlAndImage() {
        assertThat(props.appUrl("demo")).isEqualTo("http://demo.localhost");
        assertThat(props.imageFor("demo", 42)).isEqualTo("localhost:5000/demo:b42");
    }
}
