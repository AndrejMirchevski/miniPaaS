package dev.minipaas.backend.build.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The connectivity check's hard deadline, with lookups and connects that hang. */
class ConnectivityCheckTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final Duration SHORT = Duration.ofMillis(300);

    /** Ends the "hanging" lookups and connects after each test. */
    private final CountDownLatch hang = new CountDownLatch(1);

    @AfterEach
    void releaseHangingThreads() {
        hang.countDown();
        Thread.interrupted();
    }

    private InetAddress hangingLookup(String host) {
        awaitHang();
        return LOOPBACK;
    }

    private void awaitHang() {
        try {
            hang.await(60, TimeUnit.SECONDS); // like systemd-resolved retrying while offline
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Duration timed(Runnable r) {
        long start = System.nanoTime();
        r.run();
        return Duration.ofNanos(System.nanoTime() - start);
    }

    @Test
    void hangingDnsLookupIsOfflineWithinTheRealBudget() {
        ConnectivityCheck check = new ConnectivityCheck(this::hangingLookup, (a, t) -> {
            throw new AssertionError("must not connect without an address");
        }, ConnectivityCheck.BUDGET);
        AtomicBoolean online = new AtomicBoolean(true);

        Duration took = timed(() -> online.set(check.isOnline()));

        assertThat(online).isFalse();
        assertThat(took).isGreaterThanOrEqualTo(ConnectivityCheck.BUDGET.minusMillis(50))
                .isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void hangingConnectIsOfflineWithinTheBudget() {
        // a connect that ignores its timeout: the deadline must not rely on it
        ConnectivityCheck check = new ConnectivityCheck(h -> LOOPBACK, (a, t) -> awaitHang(), SHORT);
        AtomicBoolean online = new AtomicBoolean(true);

        Duration took = timed(() -> online.set(check.isOnline()));

        assertThat(online).isFalse();
        assertThat(took).isLessThan(SHORT.plusMillis(500));
    }

    @Test
    void connectGetsOnlyWhatTheLookupLeftOfTheBudget() {
        AtomicInteger connectTimeout = new AtomicInteger(-1);
        ConnectivityCheck check = new ConnectivityCheck(h -> {
            sleep(150);
            return LOOPBACK;
        }, (a, t) -> connectTimeout.set(t), SHORT);

        assertThat(check.isOnline()).isTrue();
        assertThat(connectTimeout.get()).isPositive().isLessThanOrEqualTo(150);
    }

    @Test
    void lookupThatUsesUpTheBudgetNeverConnects() {
        AtomicBoolean connected = new AtomicBoolean();
        ConnectivityCheck check = new ConnectivityCheck(h -> {
            sleep(SHORT.toMillis() + 200);
            return LOOPBACK;
        }, (a, t) -> connected.set(true), SHORT);

        assertThat(check.isOnline()).isFalse();
        sleep(400); // the abandoned probe finishes its lookup meanwhile
        assertThat(connected).isFalse();
    }

    @Test
    void realConnectToAListeningPortIsOnline() throws IOException {
        try (ServerSocket server = new ServerSocket(0, 50, LOOPBACK)) {
            ConnectivityCheck check = new ConnectivityCheck(h -> LOOPBACK,
                    (a, t) -> ConnectivityCheck.tcpConnect(new InetSocketAddress(a.getAddress(), server.getLocalPort()), t),
                    SHORT);
            assertThat(check.isOnline()).isTrue();
        }
    }

    @Test
    void refusedConnectionIsOfflineAtOnce() throws IOException {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0, 50, LOOPBACK)) {
            closedPort = s.getLocalPort();
        }
        ConnectivityCheck check = new ConnectivityCheck(h -> LOOPBACK,
                (a, t) -> ConnectivityCheck.tcpConnect(new InetSocketAddress(a.getAddress(), closedPort), t),
                Duration.ofSeconds(2));
        AtomicBoolean online = new AtomicBoolean(true);

        Duration took = timed(() -> online.set(check.isOnline()));

        assertThat(online).isFalse();
        assertThat(took).isLessThan(Duration.ofMillis(500));
    }

    @Test
    void interruptEndsTheWaitAndKeepsTheFlag() {
        ConnectivityCheck check = new ConnectivityCheck(this::hangingLookup, (a, t) -> { }, Duration.ofSeconds(10));
        Thread.currentThread().interrupt(); // a cancel during WARM

        Duration took = timed(() -> assertThat(check.isOnline()).isFalse());

        assertThat(took).isLessThan(Duration.ofMillis(500));
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
