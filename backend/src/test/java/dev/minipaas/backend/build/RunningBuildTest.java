package dev.minipaas.backend.build;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.minipaas.backend.build.BuildWorker.RunningBuild;

/** The cancel gate; the test thread plays the worker thread. */
class RunningBuildTest {

    private final RunningBuild running = new RunningBuild(1, Thread.currentThread());

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    @Test
    void cancelBeforeThePipelineIsDeliveredWhenItStarts() {
        running.cancel();
        assertThat(Thread.currentThread().isInterrupted()).isFalse(); // e.g. still in markRunning

        running.allowInterrupts();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void cancelDuringThePipelineInterruptsAtOnce() {
        running.allowInterrupts();
        running.cancel();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void cancelDuringADatabaseWriteWaitsForTheWriteToEnd() {
        running.allowInterrupts();
        AtomicBoolean interruptedDuringWrite = new AtomicBoolean();
        running.uninterruptibly(() -> {
            running.cancel(); // from another thread in real life
            interruptedDuringWrite.set(Thread.currentThread().isInterrupted());
        });
        assertThat(interruptedDuringWrite).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void interruptAlreadyPendingIsHeldBackDuringTheWriteAndRestored() {
        running.allowInterrupts();
        Thread.currentThread().interrupt(); // e.g. executor.shutdownNow()
        AtomicBoolean interruptedDuringWrite = new AtomicBoolean();
        running.uninterruptibly(() -> interruptedDuringWrite.set(Thread.currentThread().isInterrupted()));
        assertThat(interruptedDuringWrite).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void cancelAfterThePipelineIsDropped() {
        running.allowInterrupts();
        assertThat(running.forbidInterrupts()).isFalse();
        running.cancel();
        assertThat(Thread.currentThread().isInterrupted()).isFalse(); // the final DB write is safe
    }

    @Test
    void cancelOnceDeployHasStartedIsRefused() throws InterruptedException {
        running.allowInterrupts();
        running.startDeploy();
        assertThat(running.cancel()).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        running.startDeploy(); // still allowed: the refused cancel left nothing behind
    }

    @Test
    void cancelBeforeDeployKeepsDeployFromStarting() {
        running.allowInterrupts();
        assertThat(running.cancel()).isTrue();
        Thread.interrupted(); // a step that ignored the interrupt
        assertThatThrownBy(running::startDeploy).isInstanceOf(InterruptedException.class);
    }

    @Test
    void shutdownStillInterruptsDuringDeploy() throws InterruptedException {
        running.allowInterrupts();
        running.startDeploy();
        running.forceCancel();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void awaitFinishedReturnsAfterTheTimeout() {
        long start = System.nanoTime();
        running.awaitFinished(Duration.ofMillis(50));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(50));
    }
}
