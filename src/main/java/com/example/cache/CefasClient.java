package com.example.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal CefasDB HTTP client. Requests rotate across the configured nodes, retry on
 * connection errors and 503, and follow the 307 a follower returns for writes it does not lead.
 */
@ApplicationScoped
public class CefasClient {
    public record Response(int status, JsonNode body) {
    }

    private static final int MAX_REDIRECTS = 3;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final List<URI> nodes;
    private final ObjectMapper json;
    private final AtomicInteger next = new AtomicInteger(ThreadLocalRandom.current().nextInt(1024));

    CefasClient(@ConfigProperty(name = "cefas.urls") List<String> urls, ObjectMapper json) {
        this.nodes = urls.stream().map(String::trim).filter(u -> !u.isEmpty()).map(URI::create).toList();
        if (nodes.isEmpty()) {
            throw new IllegalStateException("cefas.urls must list at least one node");
        }
        this.json = json;
    }

    public List<URI> nodes() {
        return nodes;
    }

    public Response post(String path, Object body) {
        byte[] payload;
        try {
            payload = json.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Exception last = null;
        int attempts = nodes.size() * 3;
        for (int attempt = 0; attempt < attempts; attempt++) {
            URI target = nodes.get(Math.floorMod(next.getAndIncrement(), nodes.size())).resolve(path);
            try {
                Response response = send(target, payload);
                if (response.status() != 503) {
                    return response;
                }
                last = new IOException("503 from " + target + ": " + response.body());
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
            pause(attempt);
        }
        throw new UncheckedIOException("CefasDB unavailable for " + path,
                last instanceof IOException io ? io : new IOException(last));
    }

    public Response get(URI node, String path) throws IOException, InterruptedException {
        HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(node.resolve(path))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        return new Response(r.statusCode(), parse(r.body()));
    }

    private Response send(URI target, byte[] payload) throws IOException, InterruptedException {
        for (int hop = 0; ; hop++) {
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofSeconds(10))
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
            HttpResponse<byte[]> r = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            boolean redirect = r.statusCode() == 307 || r.statusCode() == 308;
            if (!redirect || hop >= MAX_REDIRECTS) {
                return new Response(r.statusCode(), parse(r.body()));
            }
            String location = r.headers().firstValue("location").orElse(null);
            if (location == null) {
                throw new IOException("redirect without Location from " + target);
            }
            target = target.resolve(location);
        }
    }

    private JsonNode parse(byte[] body) {
        if (body == null || body.length == 0) {
            return MissingNode.getInstance();
        }
        try {
            return json.readTree(body);
        } catch (IOException e) {
            return json.getNodeFactory().textNode(new String(body));
        }
    }

    private static void pause(int attempt) {
        try {
            Thread.sleep(Math.min(1000, 100L * (attempt + 1)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
