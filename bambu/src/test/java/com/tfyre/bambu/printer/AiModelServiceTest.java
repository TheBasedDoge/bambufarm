package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Thinking stays off for gemma4 when Ollama can't be asked what the model can do. */
class AiModelServiceTest {

    @TempDir
    Path dir;

    @Test
    void remembersThatAModelThinksAcrossAnOllamaOutage() throws Exception {
        final AtomicInteger shows = new AtomicInteger();
        final HttpServer ollama = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ollama.createContext("/api/show", ex -> {
            shows.incrementAndGet();
            final byte[] b = "{\"capabilities\":[\"completion\",\"vision\",\"thinking\"]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        ollama.start();
        final String url = "http://127.0.0.1:" + ollama.getAddress().getPort();

        final AiModelService up = service(url);
        assertEquals(Optional.of(false), up.think(), "asked Ollama: gemma4 thinks, so send think:false");
        up.think();
        assertEquals(1, shows.get(), "asked once, then cached");
        assertTrue(Files.readString(dir.resolve("bambu-ai-model.json")).contains("thinking"));
        ollama.stop(0);

        // Restarted app, Ollama down: the model file still says gemma4 thinks.
        final AiModelService down = service(url);
        assertEquals(Optional.of(false), down.think());

        // A model it has never seen, with Ollama down: no think flag, and only one attempt a minute.
        final long t0 = System.nanoTime();
        assertEquals(Optional.empty(), down.thinkFor("never-seen:1b", AiModelService.Think.AUTO));
        assertEquals(Optional.empty(), down.thinkFor("never-seen:1b", AiModelService.Think.AUTO));
        assertTrue(down.showFailedAt != null);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 15_000);
    }

    private AiModelService service(final String url) {
        final AiModelService s = new AiModelService();
        s.mapper = new ObjectMapper();
        final String maintenance = dir.resolve("bambu-maintenance.json").toString();
        final BambuConfig.Ollama o = (BambuConfig.Ollama) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(),
                new Class<?>[] { BambuConfig.Ollama.class }, (p, m, a) -> switch (m.getName()) {
                    case "url" -> Optional.of(url);
                    case "model" -> "gemma4:12b";
                    case "think", "keepAlive" -> Optional.empty();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        s.config = (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> switch (m.getName()) {
                    case "maintenanceFile" -> maintenance;
                    case "ollama" -> o;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        s.load();
        return s;
    }
}
