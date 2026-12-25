package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CameraWatchdogTest {

    private static final Instant T0 = Instant.parse("2026-12-14T01:28:01Z"); // 20:28 local, the first failed grab

    private static Optional<RtspSnapshotService.Health> after(final boolean... results) {
        RtspSnapshotService.Health h = null;
        Instant t = T0;
        for (final boolean ok : results) {
            h = RtspSnapshotService.next(h, t, ok);
            t = t.plus(Duration.ofMinutes(4));
        }
        return Optional.ofNullable(h);
    }

    @Test
    void healthCountsFailuresInARowFromTheFirst() {
        final RtspSnapshotService.Health h = after(true, false, false, false).orElseThrow();
        assertEquals(3, h.failures());
        assertEquals(T0.plus(Duration.ofMinutes(4)), h.firstFailure());
        assertEquals(T0, h.lastOk());
        assertEquals(0, after(false, false, true).orElseThrow().failures());
    }

    @Test
    void aCameraNobodyLooksAtIsProbed() {
        assertEquals(CameraWatchdogService.Action.PROBE, CameraWatchdogService.decide(Optional.empty(), T0, null, true));
        assertEquals(CameraWatchdogService.Action.PROBE,
                CameraWatchdogService.decide(after(true), T0.plus(Duration.ofMinutes(16)), null, true));
        assertEquals(CameraWatchdogService.Action.NOTHING,
                CameraWatchdogService.decide(after(true), T0.plus(Duration.ofMinutes(5)), null, true));
    }

    @Test
    void twoFailuresReconnectTheRelayAtMostEveryHalfHour() {
        final Instant now = T0.plus(Duration.ofMinutes(5));
        assertEquals(CameraWatchdogService.Action.NOTHING, CameraWatchdogService.decide(after(false), now, null, true));
        assertEquals(CameraWatchdogService.Action.RECONNECT, CameraWatchdogService.decide(after(false, false), now, null, true));
        assertEquals(CameraWatchdogService.Action.ALERT_ONLY,
                CameraWatchdogService.decide(after(false, false), now, now.minus(Duration.ofMinutes(10)), true));
        assertEquals(CameraWatchdogService.Action.RECONNECT,
                CameraWatchdogService.decide(after(false, false), now, now.minus(Duration.ofMinutes(31)), true));
        assertEquals(CameraWatchdogService.Action.ALERT_ONLY, CameraWatchdogService.decide(after(false, false), now, null, false));
    }

    @Test
    void reconnectReadsDeletesAndAddsThePathBack() throws Exception {
        final List<String> calls = new ArrayList<>();
        final String settings = "{\"name\":\"printer5\",\"source\":\"rtsps://bblp:secret@10.0.0.5:322/streaming/live/1\","
                + "\"rtspTransport\":\"tcp\",\"sourceFingerprint\":\"ab\"}";
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            final String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " " + ex.getRequestHeaders().getFirst("Authorization")
                    + (body.isEmpty() ? "" : " " + body));
            final byte[] out = ex.getRequestURI().getPath().contains("/get/") ? settings.getBytes(StandardCharsets.UTF_8) : new byte[0];
            ex.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                ex.getResponseBody().write(out);
            }
            ex.close();
        });
        server.start();
        try {
            final MediamtxRelayClient client = new MediamtxRelayClient();
            client.mapper = new ObjectMapper();
            client.config = config("http://127.0.0.1:" + server.getAddress().getPort() + "/", "farmapi", "pw");
            assertEquals(Optional.empty(), client.reconnect("printer5"));
        } finally {
            server.stop(0);
        }
        final String auth = "Basic " + Base64.getEncoder().encodeToString("farmapi:pw".getBytes(StandardCharsets.UTF_8));
        assertEquals(3, calls.size(), calls.toString());
        assertEquals("GET /v3/config/paths/get/printer5 " + auth, calls.get(0));
        assertEquals("DELETE /v3/config/paths/delete/printer5 " + auth, calls.get(1));
        assertTrue(calls.get(2).startsWith("POST /v3/config/paths/add/printer5 " + auth + " {"), calls.get(2));
        assertTrue(calls.get(2).contains("rtsps://bblp:secret@10.0.0.5:322/streaming/live/1"), "same source back");
        assertFalse(calls.get(2).contains("\"name\""), "the name comes from the URL");
    }

    @Test
    void withoutAnApiUrlItOnlyExplains() {
        final MediamtxRelayClient client = new MediamtxRelayClient();
        client.config = config(null, null, null);
        assertFalse(client.isConfigured());
        assertTrue(client.reconnect("printer5").orElseThrow().contains("not set"));
    }

    private static BambuConfig config(final String url, final String user, final String pass) {
        return (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> switch (m.getName()) {
                    case "mediamtxApiUrl" -> Optional.ofNullable(url);
                    case "mediamtxApiUser" -> Optional.ofNullable(user);
                    case "mediamtxApiPass" -> Optional.ofNullable(pass);
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
