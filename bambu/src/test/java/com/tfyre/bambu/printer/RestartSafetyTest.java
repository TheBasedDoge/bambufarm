package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tfyre.bambu.BambuConfig;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Finding 5 of the 18 Dec 2026 review: what survives a restart, a crash mid-save and a damaged file. */
class RestartSafetyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final TypeReference<List<String>> LIST = new TypeReference<>() {
    };

    @TempDir
    Path dir;

    // --- JsonStore ------------------------------------------------------------------------------------------------

    @Test
    void aSaveKeepsThePreviousVersionAndLeavesNoTempFile() throws IOException {
        final Path f = dir.resolve("x.json");
        JsonStore.write(MAPPER, f, List.of("a"));
        JsonStore.write(MAPPER, f, List.of("a", "b"));
        assertEquals(List.of("a", "b"), JsonStore.read(MAPPER, f, LIST).value());
        assertEquals(List.of("a"), MAPPER.readValue(JsonStore.prev(f).toFile(), LIST));
        assertTrue(Files.notExists(dir.resolve("x.json.tmp")));
    }

    @Test
    void aDamagedFileIsKeptAsideAndThePreviousVersionLoaded() throws IOException {
        final Path f = dir.resolve("x.json");
        JsonStore.write(MAPPER, f, List.of("a"));
        JsonStore.write(MAPPER, f, List.of("a", "b"));
        Files.writeString(f, "[\"a\", \"b\", \"c"); // cut off mid-write
        final JsonStore.Loaded<List<String>> loaded = JsonStore.read(MAPPER, f, LIST);
        assertEquals(List.of("a"), loaded.value());
        assertTrue(loaded.problem().contains("previous version"));
        assertEquals("[\"a\", \"b\", \"c", Files.readString(damaged(f)));
    }

    @Test
    void anEmptyFileIsDamagedNotEmpty() throws IOException {
        final Path f = dir.resolve("x.json");
        JsonStore.write(MAPPER, f, List.of("a"));
        JsonStore.write(MAPPER, f, List.of("a", "b"));
        Files.writeString(f, "");
        assertEquals(List.of("a"), JsonStore.read(MAPPER, f, LIST).value());
    }

    /** Stopped between moving the live file aside and moving the new one in: the previous version is there. */
    @Test
    void savesOfOneFileAtTheSameTimeDoNotMix() throws Exception {
        final Path f = dir.resolve("busy.json");
        final List<String> long1 = java.util.Collections.nCopies(3000, "one");
        final List<String> long2 = java.util.Collections.nCopies(5000, "two");
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            final var saves = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 40; i++) {
                final List<String> v = i % 2 == 0 ? long1 : long2;
                saves.add(pool.submit(() -> {
                    JsonStore.write(MAPPER, f, v);
                    return null;
                }));
            }
            for (final var s : saves) {
                s.get();
            }
        }
        assertTrue(List.of(3000, 5000).contains(MAPPER.readValue(f.toFile(), LIST).size()));
    }

    @Test
    void aSaveCutOffBetweenItsTwoStepsLoadsThePreviousVersion() throws IOException {
        final Path f = dir.resolve("x.json");
        JsonStore.write(MAPPER, f, List.of("a"));
        JsonStore.write(MAPPER, f, List.of("a", "b"));
        Files.delete(f);
        assertTrue(JsonStore.exists(f));
        assertEquals(List.of("a"), JsonStore.read(MAPPER, f, LIST).value());
    }

    @Test
    void whenNothingCanBeReadTheDamagedFileIsStillKept() throws IOException {
        final Path f = dir.resolve("x.json");
        Files.writeString(f, "{not json");
        assertThrows(IOException.class, () -> JsonStore.read(MAPPER, f, LIST));
        assertEquals("{not json", Files.readString(damaged(f)));
        // So the empty list the app then saves loses nothing.
        JsonStore.write(MAPPER, f, List.of());
        assertEquals("{not json", Files.readString(damaged(f)));
    }

    @Test
    void noFileAtAllIsNotAProblem() throws IOException {
        final JsonStore.Loaded<List<String>> loaded = JsonStore.read(MAPPER, dir.resolve("none.json"), LIST);
        assertNull(loaded.value());
        assertNull(loaded.problem());
    }

    // --- The dispatch pool across a restart --------------------------------------------------------------------

    @Test
    void aClaimedJobComesBackAfterARestartUnlessItReachedAPrinterQueue() throws IOException {
        final DispatchQueueService.PendingJob waiting = job("waiting");
        final DispatchQueueService.PendingJob checking = job("checking"); // bed check running at the restart
        final DispatchQueueService.PendingJob queued = job("queued"); // reached P1S's queue, pool not saved yet
        final DispatchQueueService.PendingJob sent = job("sent");
        JsonStore.write(MAPPER, dir.resolve("bambu-dispatch.json"), new DispatchQueueService.Store(List.of(waiting),
                List.of(checking, queued),
                List.of(new DispatchQueueService.SavedStart("H2D", sent, List.of(), Instant.parse("2026-12-18T20:00:00Z")))));

        final List<String> notified = new ArrayList<>();
        final DispatchQueueService d = dispatcher(Set.of("queued"), notified);
        d.load();

        assertEquals(List.of("checking", "waiting"), d.getPool().stream().map(DispatchQueueService.PendingJob::id).toList());
        assertTrue(d.getStartVerifyRemaining("H2D").isPresent(), "the unconfirmed start is checked again, not forgotten");
        assertTrue(notified.isEmpty());
    }

    @Test
    void thePoolFileFromBeforeClaimsWereSavedStillLoads() throws IOException {
        Files.writeString(dir.resolve("bambu-dispatch.json"), MAPPER.writeValueAsString(List.of(job("old1"), job("old2"))));
        final DispatchQueueService d = dispatcher(Set.of(), new ArrayList<>());
        d.load();
        assertEquals(List.of("old1", "old2"), d.getPool().stream().map(DispatchQueueService.PendingJob::id).toList());
    }

    @Test
    void aDamagedPoolFileFallsBackAndSaysSo() throws IOException {
        final Path f = dir.resolve("bambu-dispatch.json");
        JsonStore.write(MAPPER, f, new DispatchQueueService.Store(List.of(job("kept")), List.of(), List.of()));
        JsonStore.write(MAPPER, f, new DispatchQueueService.Store(List.of(job("kept"), job("newer")), List.of(), List.of()));
        Files.writeString(f, "{\"pool\": [", StandardCharsets.UTF_8);
        final List<String> notified = new ArrayList<>();
        final DispatchQueueService d = dispatcher(Set.of(), notified);
        d.load();
        assertEquals(List.of("kept"), d.getPool().stream().map(DispatchQueueService.PendingJob::id).toList());
        assertEquals(1, notified.size());
        assertTrue(Files.exists(damaged(f)));
    }

    // -------------------------------------------------------------------------------------------------------------

    private static DispatchQueueService.PendingJob job(final String id) {
        return new DispatchQueueService.PendingJob(id, new MappingPart(GcodeSource.LIBRARY, "Shelf/" + id + ".3mf", 1, 1),
                new OrderRef("etsy", "4100000010", "Etsy order #4100000010 (test)"));
    }

    private DispatchQueueService dispatcher(final Set<String> inPrinterQueues, final List<String> notified) {
        final DispatchQueueService d = new DispatchQueueService();
        d.mapper = MAPPER;
        final String maintenance = dir.resolve("bambu-maintenance.json").toString();
        d.config = (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> switch (m.getName()) {
                    case "maintenanceFile" -> maintenance;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        d.queueService = new PrintQueueService() {
            @Override
            public synchronized boolean hasJob(final String jobId) {
                return inPrinterQueues.contains(jobId);
            }
        };
        d.notificationService = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printer, final String message) {
                notified.add(message);
            }

            @Override
            public void notifyEvent(final String event, final String printer, final String message, final byte[] imageJpeg) {
                notified.add(message);
            }
        };
        return d;
    }

    private Path damaged(final Path f) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith(f.getFileName() + ".damaged-")).findFirst().orElseThrow();
        }
    }
}
