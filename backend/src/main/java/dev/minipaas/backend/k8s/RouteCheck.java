package dev.minipaas.backend.k8s;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.springframework.stereotype.Component;

/**
 * Waits until Traefik routes an app's host to it. A ready pod isn't reachable at once: Traefik
 * picks up a new Ingress and its endpoints a moment later and answers with its own placeholder
 * until then ({@code 404 page not found} / {@code no available server}).
 */
@Component
public class RouteCheck {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(REQUEST_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** @return true once any response comes from the app rather than from Traefik itself */
    public boolean waitUntilRouted(String url, Duration max, Duration interval) throws InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET().build();
        while (true) {
            try {
                HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (!isTraefikPlaceholder(r.statusCode(), r.body())) {
                    return true;
                }
            } catch (IOException e) {
                // Traefik not reachable (yet); retry until the deadline
            }
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            Thread.sleep(interval.toMillis());
        }
    }

    static boolean isTraefikPlaceholder(int status, String body) {
        String b = body == null ? "" : body.strip();
        return (status == 404 && b.equals("404 page not found"))
                || (status == 503 && b.equals("no available server"));
    }
}
