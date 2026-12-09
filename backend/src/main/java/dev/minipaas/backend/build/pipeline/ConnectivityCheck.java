package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

import org.springframework.stereotype.Component;

/**
 * "Are we online?" = can we open a TCP connection to Maven Central within 2 s.
 * Offline, a DNS lookup fails immediately; with only the fallback route via minipaas0
 * packets are dropped, so the timeout keeps this short.
 */
@Component
public class ConnectivityCheck {

    static final String HOST = "repo.maven.apache.org";
    static final int TIMEOUT_MS = 2000;

    public boolean isOnline() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, 443), TIMEOUT_MS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
