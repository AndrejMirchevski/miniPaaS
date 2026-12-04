package dev.minipaas.backend.app;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/** A registered application: where its source lives and which port it listens on. */
@Entity
@Table(name = "app", uniqueConstraints = @UniqueConstraint(name = "uk_app_name", columnNames = "name"))
public class App {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** DNS label; also the Kubernetes resource name and the host {@code <name>.localhost}. */
    @Column(nullable = false, length = AppValidator.MAX_NAME_LENGTH)
    private String name;

    @Column(nullable = false, length = 1024)
    private String gitUrl;

    /** Folder inside the repo that contains the app ("." = repo root), normalized. */
    @Column(nullable = false, length = 255)
    private String subfolder;

    /** Port the container listens on. */
    @Column(nullable = false)
    private int port;

    @Column(nullable = false)
    private Instant createdAt;

    protected App() {
        // for JPA
    }

    public App(String name, String gitUrl, String subfolder, int port, Instant createdAt) {
        this.name = name;
        this.gitUrl = gitUrl;
        this.subfolder = subfolder;
        this.port = port;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getGitUrl() {
        return gitUrl;
    }

    public String getSubfolder() {
        return subfolder;
    }

    public int getPort() {
        return port;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
