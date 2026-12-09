package dev.minipaas.backend.build;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import dev.minipaas.backend.app.App;

/**
 * One deploy attempt of an app. The source settings are copied from the app when the build is
 * queued, so the history shows what was really built.
 */
@Entity
@Table(name = "builds")
public class Build {

    public static final int MAX_ERROR_LENGTH = 2000;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "app_id", nullable = false, foreignKey = @ForeignKey(name = "fk_build_app"))
    private App app;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private BuildStatus status;

    /** Current step while running; the failing step after a failure. */
    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private BuildStep step;

    @Column(nullable = false, length = 1024)
    private String gitUrl;

    @Column(nullable = false, length = 255)
    private String subfolder;

    @Column(nullable = false)
    private int port;

    @Column(length = 40)
    private String commitSha;

    @Column(length = 255)
    private String image;

    @Column(nullable = false)
    private Instant queuedAt;

    private Instant startedAt;

    private Instant finishedAt;

    @Column(length = MAX_ERROR_LENGTH)
    private String error;

    protected Build() {
        // for JPA
    }

    public Build(App app, Instant queuedAt) {
        this.app = app;
        this.gitUrl = app.getGitUrl();
        this.subfolder = app.getSubfolder();
        this.port = app.getPort();
        this.status = BuildStatus.QUEUED;
        this.queuedAt = queuedAt;
    }

    void start(Instant now) {
        status = BuildStatus.RUNNING;
        startedAt = now;
    }

    void enterStep(BuildStep step) {
        this.step = step;
    }

    void pushed(String commitSha, String image) {
        this.commitSha = commitSha;
        this.image = image;
    }

    void succeed(String commitSha, String image, Instant now) {
        status = BuildStatus.SUCCEEDED;
        this.commitSha = commitSha;
        this.image = image;
        finishedAt = now;
    }

    void finish(BuildStatus status, BuildStep step, String commitSha, String error, Instant now) {
        this.status = status;
        if (step != null) {
            this.step = step;
        }
        if (commitSha != null) {
            this.commitSha = commitSha;
        }
        this.error = error == null || error.length() <= MAX_ERROR_LENGTH ? error
                : error.substring(0, MAX_ERROR_LENGTH - 1) + "…";
        finishedAt = now;
    }

    public Long getId() { return id; }
    public App getApp() { return app; }
    public BuildStatus getStatus() { return status; }
    public BuildStep getStep() { return step; }
    public String getGitUrl() { return gitUrl; }
    public String getSubfolder() { return subfolder; }
    public int getPort() { return port; }
    public String getCommitSha() { return commitSha; }
    public String getImage() { return image; }
    public Instant getQueuedAt() { return queuedAt; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public String getError() { return error; }
}
