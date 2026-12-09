package dev.minipaas.backend.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A minimal SSE client for tests. Reads events on a background thread into a queue;
 * an event named {@code <closed>} marks the end of the stream.
 */
public final class SseTestClient implements AutoCloseable {

    public record Event(String name, String id, String data) {
    }

    final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
    public final int status;
    final InputStream body;

    public SseTestClient(HttpClient http, String url, Map<String, String> headers) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url)).header("Accept", "text/event-stream");
        headers.forEach(req::header);
        HttpResponse<InputStream> r = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        status = r.statusCode();
        body = r.body();
        Thread.ofVirtual().start(this::read);
    }

    private void read() {
        try (var reader = new BufferedReader(new InputStreamReader(body))) {
            String name = null, id = null;
            StringBuilder data = null;
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isEmpty()) {
                    if (data != null) {
                        events.add(new Event(name == null ? "message" : name, id, data.toString()));
                    }
                    name = id = null;
                    data = null;
                } else if (!line.startsWith(":")) {
                    int c = line.indexOf(':');
                    String field = c < 0 ? line : line.substring(0, c);
                    String value = c < 0 ? "" : line.substring(c + 1).replaceFirst("^ ", "");
                    switch (field) {
                        case "event" -> name = value;
                        case "id" -> id = value;
                        case "data" -> data = data == null ? new StringBuilder(value) : data.append('\n').append(value);
                        default -> { }
                    }
                }
            }
        } catch (Exception e) {
            // closed by the test
        }
        events.add(new Event("<closed>", null, null));
    }

    public Event next() throws InterruptedException {
        Event e = events.poll(10, TimeUnit.SECONDS);
        assertThat(e).as("expected another SSE event").isNotNull();
        return e;
    }

    /** All events until the server closes the stream. */
    public List<Event> rest() throws InterruptedException {
        List<Event> all = new ArrayList<>();
        for (Event e = next(); !e.name().equals("<closed>"); e = next()) {
            all.add(e);
        }
        return all;
    }

    @Override
    public void close() throws Exception {
        body.close();
    }
}
