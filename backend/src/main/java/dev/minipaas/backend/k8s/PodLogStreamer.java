package dev.minipaas.backend.k8s;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import io.fabric8.kubernetes.client.KubernetesClientException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.k8s.PodLogService.FollowedLog;

/**
 * Follows an app's pod log as Server-Sent Events:
 * <pre>
 * event: pod    data: {"name": "...", "build": 42}     (once, first)
 * event: line   data: one log line                     (last {@code tail} lines, then live)
 * event: end    data: {"reason": "..."}                (container stopped, pod replaced, shutdown)
 * : keepalive                                          (comment, minipaas.sse-heartbeat)
 * </pre>
 * Lines carry no ids: a pod log can't be resumed at a position. A client should close its
 * EventSource on {@code end} and open a new stream to see the next pod (e.g. after a deploy).
 * Each client has a reader thread (blocking on the Kubernetes stream) and a sender thread
 * (network writes, heartbeats), both virtual.
 */
@Component
public class PodLogStreamer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PodLogStreamer.class);
    /** Longest a single follow request stays open. */
    static final Duration MAX_STREAM = Duration.ofHours(12);
    static final int MAX_LINE_LENGTH = 8192;

    private final PodLogService logs;
    private final Duration heartbeat;
    private final Set<Stream> open = ConcurrentHashMap.newKeySet();
    private volatile boolean running;

    public PodLogStreamer(PodLogService logs, MinipaasProperties props) {
        this.logs = logs;
        this.heartbeat = props.sseHeartbeat();
    }

    /** Throws (→ HTTP error) before the stream starts if there's no pod or k3s can't be reached. */
    public SseEmitter follow(String app, int tail) {
        FollowedLog followed = logs.follow(app, tail);
        SseEmitter emitter = new SseEmitter(MAX_STREAM.toMillis());
        Stream stream = new Stream(app, followed, emitter);
        open.add(stream);
        emitter.onCompletion(stream::stop);
        emitter.onTimeout(stream::stop);
        emitter.onError(e -> stream.stop());
        stream.start();
        return emitter;
    }

    int openStreams() {
        return open.size();
    }

    // ---- lifecycle: end open streams before the web server's graceful shutdown waits for them

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        open.forEach(s -> s.end("MiniPaaS is shutting down"));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!open.isEmpty() && System.nanoTime() < until) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private record Line(String text) {
    }

    private record End(String reason) {
    }

    private final class Stream {

        final String app;
        final FollowedLog followed;
        final SseEmitter emitter;
        final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean stopped = new AtomicBoolean();
        volatile Thread reader;
        volatile Thread sender;

        Stream(String app, FollowedLog followed, SseEmitter emitter) {
            this.app = app;
            this.followed = followed;
            this.emitter = emitter;
        }

        void start() {
            String pod = followed.pod().name();
            reader = Thread.ofVirtual().name("pod-log-read-" + pod).start(this::read);
            sender = Thread.ofVirtual().name("pod-log-send-" + pod).start(this::send);
        }

        void end(String reason) {
            queue.add(new End(reason));
        }

        private void read() {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(followed.watch().getOutput(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null && !stopped.get();) {
                    queue.add(new Line(line.length() > MAX_LINE_LENGTH
                            ? line.substring(0, MAX_LINE_LENGTH) + " …[line truncated]" : line));
                }
                end(closeReason());
            } catch (IOException e) {
                if (!stopped.get()) {
                    end("log stream broken: " + e.getMessage());
                }
            }
        }

        /** Why the Kubernetes log stream ended: its error, if it reported one. */
        private String closeReason() {
            try {
                Throwable t = followed.watch().onClose().toCompletableFuture().get(1, TimeUnit.SECONDS);
                if (t instanceof KubernetesClientException k && k.getStatus() != null
                        && k.getStatus().getMessage() != null) {
                    return k.getStatus().getMessage();
                }
                if (t != null) {
                    return "log stream failed: " + RuntimeStatusService.rootMessage(t);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                // no reason reported
            }
            return "log ended: the container stopped or the pod was replaced";
        }

        private void send() {
            try {
                emitter.send(SseEmitter.event().name("pod").data(followed.pod(), MediaType.APPLICATION_JSON));
                while (!stopped.get()) {
                    Object item = queue.poll(heartbeat.toMillis(), TimeUnit.MILLISECONDS);
                    if (item == null) {
                        emitter.send(SseEmitter.event().comment("keepalive")); // also detects dead clients
                    } else if (item instanceof Line l) {
                        emitter.send(SseEmitter.event().name("line").data(l.text()));
                    } else if (item instanceof End e) {
                        emitter.send(SseEmitter.event().name("end").data(Map.of("reason", e.reason()),
                                MediaType.APPLICATION_JSON));
                        emitter.complete();
                        stop();
                    }
                }
            } catch (InterruptedException e) {
                // stopped
            } catch (IOException | IllegalStateException e) {
                log.debug("pod log client of '{}' went away: {}", app, e.toString());
                stop();
                emitter.completeWithError(e);
            } catch (RuntimeException e) {
                log.warn("pod log stream of '{}' failed", app, e);
                stop();
                emitter.completeWithError(e);
            }
        }

        void stop() {
            if (stopped.compareAndSet(false, true)) {
                open.remove(this);
                followed.watch().close();
                for (Thread t : new Thread[] { reader, sender }) {
                    if (t != null && t != Thread.currentThread()) {
                        t.interrupt();
                    }
                }
            }
        }
    }
}
