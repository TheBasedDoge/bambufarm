package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/**
 * Talks to the mediamtx relay's control API to reconnect one camera path.
 * <p>
 * <b>Why a reconnect, and why this way.</b> On 2026-12-13 the H2D's picture stopped while its RTSPS session to
 * the relay stayed open: mediamtx reported the path online all evening and its read timeout never fired, every
 * reader got a session and no frame, and only restarting the relay brought the picture back - its first act on
 * starting was a fresh connection to the printer. This does the same for one path, without a restart: read the
 * path's configuration, delete the path (closing its source), add it back with the same configuration (a new
 * source, a new connection). The configuration holds the printer's access code in its source URL, so it is passed
 * straight through and never logged.
 * <p>
 * {@link CameraRelayService} uses the same API to add, change and remove printers. One call at a time: a reconnect
 * deletes the path for a moment, and an addition in between would make it fail.
 */
@ApplicationScoped
public class MediamtxRelayClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    public boolean isConfigured() {
        return config.mediamtxApiUrl().filter(u -> !u.isBlank()).isPresent();
    }

    /**
     * Drops and re-creates the relay path, so mediamtx opens a fresh connection to the camera.
     *
     * @return empty on success, otherwise why it failed (no secrets in it)
     */
    public synchronized Optional<String> reconnect(final String path) {
        final Optional<String> base = config.mediamtxApiUrl().map(u -> u.replaceAll("/+$", "")).filter(u -> !u.isBlank());
        if (base.isEmpty()) {
            return Optional.of("bambu.mediamtx-api-url is not set");
        }
        final String name = URLEncoder.encode(path, StandardCharsets.UTF_8);
        try {
            final HttpResponse<String> got = send(request(base.get() + "/v3/config/paths/get/" + name).GET());
            if (got.statusCode() != 200) {
                return Optional.of("reading the path's settings answered " + got.statusCode() + " " + brief(got.body()));
            }
            final String body = forAdd(mapper, got.body());
            final HttpResponse<String> del = send(request(base.get() + "/v3/config/paths/delete/" + name).DELETE());
            if (del.statusCode() != 200) {
                return Optional.of("deleting the path answered " + del.statusCode() + " " + brief(del.body()));
            }
            // From here the path is gone until it is added back: try twice before giving up.
            HttpResponse<String> add = null;
            for (int attempt = 1; attempt <= 2; attempt++) {
                add = send(request(base.get() + "/v3/config/paths/add/" + name)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)));
                if (add.statusCode() == 200) {
                    Log.infof("MediamtxRelayClient: reconnected relay path %s", path);
                    return Optional.empty();
                }
                Thread.sleep(2000);
            }
            Log.errorf("MediamtxRelayClient: relay path %s was deleted but could NOT be added back (%d %s) - its camera is "
                    + "off until the relay restarts: docker compose restart mediamtx", path, add.statusCode(), brief(add.body()));
            return Optional.of("adding the path back answered " + add.statusCode() + " " + brief(add.body())
                    + " - restart the relay: docker compose restart mediamtx");
        } catch (IOException ex) {
            return Optional.of("the relay API did not answer (" + ex.getClass().getSimpleName() + ": " + ex.getMessage() + ")");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.of("interrupted");
        }
    }

    /** One camera in the relay's configuration: where it pulls from, and the certificate it expects there. */
    record Path(String source, String fingerprint, boolean onDemand) {
    }

    /** What the relay is doing with a path right now. {@code configured} is false when a program publishes to it instead. */
    record Live(boolean ready, boolean configured) {
    }

    synchronized Optional<Path> path(final String name) throws IOException, InterruptedException {
        return get("/v3/config/paths/get/", name).map(n -> new Path(n.path("source").asText(""), n.path("sourceFingerprint").asText(""),
                n.path("sourceOnDemand").asBoolean()));
    }

    synchronized Optional<Live> live(final String name) throws IOException, InterruptedException {
        return get("/v3/paths/get/", name).map(n -> new Live(n.path("ready").asBoolean(), name.equals(n.path("confName").asText())));
    }

    /** Adds the path, or changes only these two values of the one that is there. */
    synchronized void put(final String name, final Path path) throws IOException, InterruptedException {
        final boolean there = path(name).isPresent();
        final HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(
                mapper.createObjectNode().put("source", path.source()).put("sourceFingerprint", path.fingerprint())));
        expectOk(send(request(base() + "/v3/config/paths/" + (there ? "patch/" : "add/") + encode(name))
                .header("Content-Type", "application/json").method(there ? "PATCH" : "POST", body)));
    }

    synchronized void remove(final String name) throws IOException, InterruptedException {
        expectOk(send(request(base() + "/v3/config/paths/delete/" + encode(name)).DELETE()));
    }

    private Optional<JsonNode> get(final String call, final String name) throws IOException, InterruptedException {
        final HttpResponse<String> got = send(request(base() + call + encode(name)).GET());
        if (got.statusCode() == 404) {
            return Optional.empty();
        }
        expectOk(got);
        return Optional.of(mapper.readTree(got.body()));
    }

    private static void expectOk(final HttpResponse<String> response) throws IOException {
        if (response.statusCode() == 401) {
            throw new IOException("it refused the app's user or password");
        }
        if (response.statusCode() != 200) {
            throw new IOException("it answered " + response.statusCode() + " " + brief(response.body()));
        }
    }

    private String base() {
        return config.mediamtxApiUrl().orElseThrow().replaceAll("/+$", "");
    }

    private static String encode(final String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8);
    }

    private HttpRequest.Builder request(final String url) {
        final HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT);
        config.mediamtxApiUser().filter(u -> !u.isBlank()).ifPresent(u -> b.header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString((u + ":" + config.mediamtxApiPass().orElse("")).getBytes(StandardCharsets.UTF_8))));
        return b;
    }

    private HttpResponse<String> send(final HttpRequest.Builder b) throws IOException, InterruptedException {
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The settings as read back, ready to add again: the path's name is given by the URL, not the body. */
    static String forAdd(final ObjectMapper mapper, final String settings) throws IOException {
        final ObjectNode node = (ObjectNode) mapper.readTree(settings);
        node.remove("name");
        return mapper.writeValueAsString(node);
    }

    /** Start of an error body, for the log. mediamtx quotes an address it can't read, so the login in it comes out first. */
    static String brief(final String body) {
        final String b = body == null ? "" : body.replaceAll("\\s+", " ").replaceAll("://[^/ ]*@", "://").strip();
        return b.length() <= 160 ? b : b.substring(0, 157) + "...";
    }
}
