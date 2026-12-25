package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which Ollama model the AI checks use, picked on the AI settings page instead of only in the config file.
 * <p>
 * A model chosen here is kept in {@code bambu-ai-model.json} and wins over {@code bambu.ollama.model}; clearing
 * it goes back to the config. Thinking is per choice: AUTO sends {@code think:false} to any model that can think
 * (gemma4, qwen3.5 - left to think they took 11-30 s a frame and sometimes never answered) and nothing to one
 * that can't (gemma3), unless {@code bambu.ollama.think} says otherwise.
 */
@ApplicationScoped
public class AiModelService {

    public enum Think {
        AUTO, OFF, ON
    }

    /** One installed model, as Ollama lists it. */
    public record ModelInfo(String name, long sizeBytes, String parameterSize, String quantization, Set<String> capabilities) {

        public boolean vision() {
            return capabilities.contains("vision");
        }

        public boolean thinking() {
            return capabilities.contains("thinking");
        }
    }

    /**
     * What's kept in {@code bambu-ai-model.json}. {@code capabilities} remembers what each model said it can do,
     * so a check still sends {@code think:false} to gemma4 when Ollama is down or slow to answer /api/show.
     */
    record Stored(String model, Think think, String setAt, Map<String, List<String>> capabilities) {
    }

    /** After /api/show fails, don't ask again for this long - each try costs a connect timeout on every check. */
    static final Duration SHOW_RETRY = Duration.ofSeconds(60);
    /** Loading a model onto the GPU took up to 92 s. */
    private static final Duration LOAD_TIMEOUT = Duration.ofMinutes(4);

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Set<String>> capabilities = new ConcurrentHashMap<>();
    private volatile Stored stored = new Stored(null, Think.AUTO, null, Map.of());
    volatile Instant showFailedAt;

    void onStart(@Observes final StartupEvent ev) {
        load();
        warmUp();
    }

    synchronized void load() {
        final Path path = path();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            final JsonStore.Loaded<Stored> l = JsonStore.read(mapper, path, Stored.class);
            if (l.value() != null) {
                final Map<String, List<String>> caps = l.value().capabilities() == null ? Map.of() : l.value().capabilities();
                stored = new Stored(blankToNull(l.value().model()), l.value().think() == null ? Think.AUTO : l.value().think(),
                        l.value().setAt(), caps);
                caps.forEach((m, c) -> capabilities.put(m, Set.copyOf(c)));
            }
            if (l.problem() != null) {
                Log.warnf("AiModelService: %s", l.problem());
            }
        } catch (Exception ex) {
            Log.errorf(ex, "AiModelService: could not read %s - using %s", path, config.ollama().model());
        }
    }

    /** The model the live checks use now. */
    public String model() {
        final String m = stored.model();
        return m != null ? m : config.ollama().model();
    }

    /** True when the model comes from this page rather than the config file. */
    public boolean overridden() {
        return stored.model() != null;
    }

    public Think thinkMode() {
        return stored.think();
    }

    /** What to send as {@code think} for the live model (empty = leave it out). */
    public Optional<Boolean> think() {
        return thinkFor(model(), thinkMode());
    }

    /** What to send as {@code think} for a model and a mode - also used by the test bench for models not live. */
    public Optional<Boolean> thinkFor(final String model, final Think mode) {
        return switch (mode == null ? Think.AUTO : mode) {
            case OFF -> Optional.of(false);
            case ON -> Optional.of(true);
            case AUTO -> config.ollama().think().or(() -> canThink(model) ? Optional.of(false) : Optional.empty());
        };
    }

    /**
     * Chooses the live model. Null or blank goes back to {@code bambu.ollama.model}. Refuses a model Ollama doesn't
     * list as vision-capable, because every check sends a picture and a text-only model would answer blind.
     */
    public synchronized void choose(final String model, final Think think) throws Exception {
        final String m = blankToNull(model);
        if (m != null) {
            final Optional<ModelInfo> info = installed().stream().filter(i -> i.name().equals(m)).findFirst();
            if (info.isEmpty()) {
                throw new IllegalArgumentException(m + " is not installed on the Ollama server");
            }
            if (!info.get().vision()) {
                throw new IllegalArgumentException(m + " can't take images");
            }
        }
        final Stored next = new Stored(m, think == null ? Think.AUTO : think, Instant.now().toString(), stored.capabilities());
        JsonStore.write(mapper, path(), next);
        final String before = model();
        stored = next;
        if (!before.equals(model())) {
            Thread.ofVirtual().name("ai-model-switch").start(() -> {
                unload(before);
                warmUp();
            });
        } else {
            warmUp();
        }
        Log.infof("AiModelService: AI checks now use %s (thinking %s) - was %s", model(), next.think(), before);
    }

    /** Every model installed on the primary Ollama server, vision-capable ones first. */
    public List<ModelInfo> installed() throws Exception {
        final String base = config.ollama().url().map(AiModelService::stripSlash)
                .orElseThrow(() -> new IllegalStateException("Ollama is not configured"));
        final JsonNode tags = mapper.readTree(get(base + "/api/tags"));
        final List<ModelInfo> out = new ArrayList<>();
        for (final JsonNode m : tags.path("models")) {
            final String name = m.path("name").asText();
            final Set<String> caps = fetchCapabilities(base, name);
            out.add(new ModelInfo(name, m.path("size").asLong(), m.path("details").path("parameter_size").asText(""),
                    m.path("details").path("quantization_level").asText(""), caps));
        }
        out.sort(Comparator.comparing((ModelInfo i) -> !i.vision()).thenComparing(ModelInfo::name));
        return out;
    }

    /**
     * Whether Ollama says the model can think. Asked once per model and remembered in the model file, so an
     * Ollama outage or blip doesn't quietly turn thinking back on for gemma4 (~30 s an answer). While Ollama
     * isn't answering, it's asked at most once a minute.
     */
    public boolean canThink(final String model) {
        Set<String> caps = capabilities.get(model);
        if (caps == null) {
            final Instant failed = showFailedAt;
            if (failed != null && Instant.now().isBefore(failed.plus(SHOW_RETRY))) {
                return false;
            }
            try {
                final String base = config.ollama().url().map(AiModelService::stripSlash).orElse(null);
                caps = base == null ? Set.of() : fetchCapabilities(base, model);
                showFailedAt = null;
            } catch (Exception ex) {
                showFailedAt = Instant.now();
                Log.warnf("AiModelService: could not ask Ollama what %s can do (%s) - not sending think until it answers",
                        model, ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : ": " + ex.getMessage()));
                return false;
            }
        }
        return caps.contains("thinking");
    }

    /**
     * Asks Ollama about the live model in the background, and has it loaded onto the GPU: loading takes 40-90 s, more
     * than a check waits, so the first check after a restart used to time out. An empty prompt only loads.
     */
    void warmUp() {
        Thread.ofVirtual().name("ai-model-warmup").start(() -> {
            final String model = model();
            canThink(model);
            loadModel(model);
        });
    }

    /** Takes a model off the GPU. One that is kept loaded for good leaves no room for another, which then crawls or hangs. */
    void unload(final String model) {
        load(model, 0);
    }

    private void loadModel(final String model) {
        load(model, config.ollama().keepAlive().filter(k -> !k.isBlank()).map(OllamaService::keepAliveValue).orElse(null));
    }

    private void load(final String model, final Object keepAlive) {
        final Optional<String> base = config.ollama().url().filter(u -> !u.isBlank()).map(AiModelService::stripSlash);
        if (base.isEmpty()) {
            return;
        }
        try {
            final Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("model", model);
            if (keepAlive != null) {
                body.put("keep_alive", keepAlive);
            }
            final long t0 = System.nanoTime();
            final HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base.get() + "/api/generate"))
                    .timeout(LOAD_TIMEOUT).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 300) {
                Log.warnf("AiModelService: Ollama could not load %s: HTTP %d", model, r.statusCode());
            } else {
                Log.infof("AiModelService: %s is %s (%.1f s)", model, Integer.valueOf(0).equals(keepAlive) ? "unloaded" : "loaded",
                        (System.nanoTime() - t0) / 1e9);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            Log.warnf("AiModelService: could not load %s ahead of time (%s)", model, ex.getClass().getSimpleName());
        }
    }

    private Set<String> fetchCapabilities(final String base, final String model) throws Exception {
        final Set<String> cached = capabilities.get(model);
        if (cached != null) {
            return cached;
        }
        final HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/show"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("model", model))))
                .build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + r.statusCode() + " from /api/show");
        }
        final Set<String> caps = new java.util.TreeSet<>();
        mapper.readTree(r.body()).path("capabilities").forEach(c -> caps.add(c.asText()));
        capabilities.put(model, Set.copyOf(caps));
        remember(model, List.copyOf(caps));
        return capabilities.get(model);
    }

    /** Keeps what a model can do in the model file, once per model (and again if it changes). */
    private synchronized void remember(final String model, final List<String> caps) {
        final Map<String, List<String>> known = stored.capabilities() == null ? Map.of() : stored.capabilities();
        if (caps.equals(known.get(model))) {
            return;
        }
        final Map<String, List<String>> next = new java.util.TreeMap<>(known);
        next.put(model, caps);
        final Stored s = new Stored(stored.model(), stored.think(), stored.setAt(), next);
        try {
            JsonStore.write(mapper, path(), s);
            stored = s;
        } catch (Exception ex) {
            Log.warnf("AiModelService: could not save what %s can do: %s", model, ex.getMessage());
        }
    }

    private String get(final String url) throws Exception {
        final HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + r.statusCode() + " from " + url);
        }
        return r.body();
    }

    private Path path() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve("bambu-ai-model.json");
    }

    static String stripSlash(final String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String blankToNull(final String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
