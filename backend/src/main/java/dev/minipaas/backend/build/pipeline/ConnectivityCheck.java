package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * "Are we online?" = can we resolve Maven Central and open a TCP connection to it, all within
 * {@link #BUDGET} (2 s).
 *
 * <p>The budget is a hard deadline for the caller, DNS included. Offline, the DNS lookup is what
 * hangs: systemd-resolved keeps retrying its servers while the fallback default route (via
 * {@code minipaas0}) drops the packets, and Java's lookup has no timeout (130 s were seen). So the
 * lookup and the connect run on a virtual thread, and the caller waits at most the budget. A lookup
 * that outlives it is abandoned: it ends whenever the resolver gives up, and its result is ignored.
 */
@Component
public class ConnectivityCheck {

    private static final Logger log = LoggerFactory.getLogger(ConnectivityCheck.class);

    static final String HOST = "repo.maven.apache.org";
    static final int PORT = 443;
    static final Duration BUDGET = Duration.ofSeconds(2);

    /** Name lookup; may block for as long as the system resolver likes. */
    interface Resolver {
        InetAddress resolve(String host) throws IOException;
    }

    /** TCP connect, then close; should honour {@code timeoutMs}, but the deadline doesn't rely on it. */
    interface Connector {
        void connect(InetSocketAddress address, int timeoutMs) throws IOException;
    }

    private final Resolver resolver;
    private final Connector connector;
    private final Duration budget;

    public ConnectivityCheck() {
        this(InetAddress::getByName, ConnectivityCheck::tcpConnect, BUDGET);
    }

    ConnectivityCheck(Resolver resolver, Connector connector, Duration budget) {
        this.resolver = resolver;
        this.connector = connector;
        this.budget = budget;
    }

    /** Never takes (much) longer than the budget; an interrupt ends it at once (→ false, flag kept). */
    public boolean isOnline() {
        long deadline = System.nanoTime() + budget.toNanos();
        CompletableFuture<Void> probe = new CompletableFuture<>();
        Thread.ofVirtual().name("connectivity-check").start(() -> {
            try {
                InetAddress address = resolver.resolve(HOST);
                long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (leftMs <= 0) {
                    throw new IOException("DNS lookup used up the whole budget");
                }
                connector.connect(new InetSocketAddress(address, PORT), (int) leftMs);
                probe.complete(null);
            } catch (Throwable t) {
                probe.completeExceptionally(t);
            }
        });
        try {
            probe.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            return true;
        } catch (TimeoutException e) {
            log.info("offline: {}:{} not reachable within {} ms (DNS lookup or connect hangs)", HOST, PORT,
                    budget.toMillis());
            return false;
        } catch (ExecutionException e) {
            log.info("offline: {}:{}: {}", HOST, PORT, e.getCause().toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static void tcpConnect(InetSocketAddress address, int timeoutMs) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(address, timeoutMs);
        }
    }
}
