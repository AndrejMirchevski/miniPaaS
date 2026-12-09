package dev.minipaas.backend.build;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.minipaas.backend.build.dto.BuildResponse;
import dev.minipaas.backend.build.log.BuildLogHub;
import dev.minipaas.backend.build.log.BuildLogListener;
import dev.minipaas.backend.config.MinipaasProperties;

/**
 * Streams a build log as Server-Sent Events:
 * <pre>
 * event: build   data: {current build as JSON}           (once, first)
 * event: line    id: 1, 2, 3, ...   data: one log line   (replay, then live)
 * event: end     data: {final build as JSON}             (then the stream completes)
 * : keepalive                                            (comment, minipaas.sse-heartbeat)
 * </pre>
 * Line ids are line numbers: a reconnecting EventSource sends {@code Last-Event-ID} and the
 * stream continues after that line.
 */
@Component
public class BuildLogStreamer {

    private static final Logger log = LoggerFactory.getLogger(BuildLogStreamer.class);
    private final BuildLogHub hub;
    private final BuildService builds;
    private final Duration timeout;
    private final Duration heartbeat;

    public BuildLogStreamer(BuildLogHub hub, BuildService builds, MinipaasProperties props) {
        this.hub = hub;
        this.builds = builds;
        this.timeout = props.buildTimeout().plusMinutes(5);
        this.heartbeat = props.sseHeartbeat();
    }

    /**
     * @param afterLine skip lines 1..afterLine (from Last-Event-ID); 0 = everything
     */
    public SseEmitter stream(Build build, long afterLine) {
        SseEmitter emitter = new SseEmitter(timeout.toMillis());
        Subscription sub = new Subscription(build.getId(), afterLine, emitter);
        emitter.onCompletion(sub::stop);
        emitter.onTimeout(sub::stop);
        emitter.onError(e -> sub.stop());

        sub.queue.add(BuildResponse.from(build));
        hub.subscribeOrAwait(build.getId(), !build.getStatus().isActive(), sub);
        sub.start();
        return emitter;
    }

    private record Line(long number, String text) {
    }

    private static final Object END = new Object();

    /**
     * One client. The hub calls onLine/onClose while holding the log's lock, so they only
     * enqueue; a virtual thread does the (possibly slow) network writes. The queue is bounded
     * in practice by the 20 MB log cap.
     */
    private final class Subscription implements BuildLogListener {

        final long buildId;
        final long afterLine;
        final SseEmitter emitter;
        final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean stopped = new AtomicBoolean();
        long lineNumber; // only touched under the log's lock
        volatile Thread sender;

        Subscription(long buildId, long afterLine, SseEmitter emitter) {
            this.buildId = buildId;
            this.afterLine = afterLine;
            this.emitter = emitter;
        }

        @Override
        public void onLine(String line) {
            if (stopped.get()) {
                throw new IllegalStateException("client gone"); // makes the log drop this listener
            }
            long n = ++lineNumber;
            if (n > afterLine) {
                queue.add(new Line(n, line));
            }
        }

        @Override
        public void onClose() {
            queue.add(END);
        }

        void start() {
            sender = Thread.ofVirtual().name("sse-build-" + buildId).start(this::send);
        }

        private void send() {
            try {
                while (!stopped.get()) {
                    Object item = queue.poll(heartbeat.toMillis(), TimeUnit.MILLISECONDS);
                    if (item == null) {
                        emitter.send(SseEmitter.event().comment("keepalive")); // also detects dead clients
                    } else if (item instanceof Line l) {
                        emitter.send(SseEmitter.event().id(Long.toString(l.number())).name("line").data(l.text()));
                    } else if (item instanceof BuildResponse b) {
                        emitter.send(SseEmitter.event().name("build").data(b, MediaType.APPLICATION_JSON));
                    } else if (item == END) {
                        emitter.send(SseEmitter.event().name("end")
                                .data(BuildResponse.from(builds.get(buildId)), MediaType.APPLICATION_JSON));
                        emitter.complete();
                        stop();
                    }
                }
            } catch (InterruptedException e) {
                // stopped
            } catch (IOException | IllegalStateException e) {
                log.debug("SSE client of build {} went away: {}", buildId, e.toString());
                stop();
                emitter.completeWithError(e);
            } catch (RuntimeException e) {
                log.warn("SSE stream of build {} failed", buildId, e);
                stop();
                emitter.completeWithError(e);
            }
        }

        void stop() {
            if (stopped.compareAndSet(false, true)) {
                hub.unsubscribe(buildId, this);
                Thread t = sender;
                if (t != null && t != Thread.currentThread()) {
                    t.interrupt();
                }
            }
        }
    }
}
