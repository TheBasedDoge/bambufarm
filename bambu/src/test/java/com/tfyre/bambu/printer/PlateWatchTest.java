package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.junit.jupiter.api.Test;

/** A plate that stays bare is noticed; plastic, moving heads and changing light are not mistaken for it or each other. */
class PlateWatchTest {

    private static final PlateGrowth GROWTH = new PlateGrowth();
    private static final PlateGrowth.Limits NORMAL = new PlateGrowth.Limits(PlateWatchService.PLASTIC, PlateWatchService.READABLE / 100.0);

    /** A speckled plate: the same speckles for the same {@code plate}, with camera noise, light, a head and maybe a part. */
    private static PlateGrowth.Frame frame(final long plate, final long noise, final double light, final int headX, final boolean part) {
        final BufferedImage img = new BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB);
        final Random speckle = new Random(plate);
        for (int y = 0; y < 720; y += 3) {
            for (int x = 0; x < 1280; x += 3) {
                final int v = (int) Math.min(255, (60 + speckle.nextGaussian() * 28) * light);
                final int c = Math.max(0, v);
                for (int dy = 0; dy < 3; dy++) {
                    for (int dx = 0; dx < 3 && x + dx < 1280; dx++) {
                        img.setRGB(x + dx, Math.min(719, y + dy), c << 16 | c << 8 | c);
                    }
                }
            }
        }
        final Graphics2D g = img.createGraphics();
        if (part) {
            g.setColor(new Color(22, 22, 30));
            g.fillRect(560, 170, 260, 90);
        }
        g.setColor(new Color(12, 12, 14));
        g.fillRect(headX, 0, 260, 190);
        g.dispose();
        final Random r = new Random(noise);
        for (int i = 0; i < 250_000; i++) {
            final int x = r.nextInt(1280);
            final int y = r.nextInt(720);
            final int v = Math.max(0, Math.min(255, (img.getRGB(x, y) & 0xFF) + r.nextInt(13) - 6));
            img.setRGB(x, y, v << 16 | v << 8 | v);
        }
        return PlateGrowth.prepare(img);
    }

    private static final List<PlateGrowth.Frame> EARLY = List.of(frame(1, 1, 1, 0, false), frame(1, 2, 1, 500, false),
            frame(1, 3, 1.1, 950, false));

    @Test
    void aPlateThatStaysBareIsBare() {
        final PlateGrowth.Reading r = GROWTH.measure(EARLY, List.of(frame(1, 7, 1.2, 300, false), frame(1, 8, 0.8, 800, false)));
        assertTrue(r.bare(NORMAL), r.toString());
    }

    @Test
    void plasticOnThePlateIsSeen() {
        final PlateGrowth.Reading r = GROWTH.measure(EARLY, List.of(frame(1, 7, 1.2, 0, true), frame(1, 8, 0.9, 950, true)));
        assertTrue(r.printed(NORMAL), r.toString());
    }

    @Test
    void aPlateThatMovedCannotBeRead() {
        final PlateGrowth.Reading r = GROWTH.measure(List.of(frame(1, 1, 1, 0, false), frame(2, 2, 1, 500, false)),
                List.of(frame(3, 7, 1, 300, false)));
        assertFalse(r.printed(NORMAL), r.toString());
        assertFalse(r.bare(NORMAL), "no verdict: " + r);
    }

    private static final PlateGrowth.Reading BARE = new PlateGrowth.Reading(0.6, 120);
    private static final PlateGrowth.Reading UNREADABLE = new PlateGrowth.Reading(0.1, 0);
    private static final PlateGrowth.Reading PRINTED = new PlateGrowth.Reading(0.6, 3000);

    private static Optional<PlateWatchService.Verdict> at(final int minutes, final int layer, final PlateGrowth.Reading... r) {
        return PlateWatchService.verdict(List.of(r), Duration.ofMinutes(minutes), layer, NORMAL);
    }

    @Test
    void theLimitsDecideWhatCounts() {
        final List<PlateGrowth.Reading> small = List.of(new PlateGrowth.Reading(0.6, 400), new PlateGrowth.Reading(0.6, 400),
                new PlateGrowth.Reading(0.6, 400));
        assertEquals(Optional.of(PlateWatchService.Verdict.BARE), PlateWatchService.verdict(small, Duration.ofMinutes(12), 1, NORMAL));
        assertEquals(Optional.of(PlateWatchService.Verdict.PRINTED),
                PlateWatchService.verdict(small, Duration.ofMinutes(12), 1, new PlateGrowth.Limits(300, 0.25)));
        assertEquals(Optional.empty(), PlateWatchService.verdict(small, Duration.ofMinutes(12), 1, new PlateGrowth.Limits(600, 0.7)),
                "too little of the plate readable");
    }

    @Test
    void bareTakesTwelveMinutesAndThreeReadings() {
        assertEquals(Optional.empty(), at(11, 1, BARE, BARE, BARE));
        assertEquals(Optional.of(PlateWatchService.Verdict.BARE), at(12, 7, BARE, BARE, BARE));
        assertEquals(Optional.empty(), at(12, 1, BARE, UNREADABLE, BARE), "one that can't be read doesn't count");
        assertEquals(Optional.empty(), at(12, 1, BARE, BARE));
    }

    /** P1S-3 on 2026-12-22: the readings as they were, and the one that came nine seconds after the old verdict. */
    @Test
    void thinPartsThatShowUpLateAreNotAClog() {
        final PlateGrowth.Reading late = new PlateGrowth.Reading(0.93, 751);
        final PlateGrowth.Reading[] before = {new PlateGrowth.Reading(0.93, 0), new PlateGrowth.Reading(0.93, 0), new PlateGrowth.Reading(0.93, 61)};
        assertEquals(Optional.empty(), at(9, 5, before));
        assertEquals(Optional.of(PlateWatchService.Verdict.PRINTED), at(10, 6, before[0], before[1], before[2], late));
    }

    @Test
    void plasticSettlesItAndAPlateThatCannotBeReadGivesUp() {
        assertEquals(Optional.of(PlateWatchService.Verdict.PRINTED), at(6, 1, PRINTED));
        assertEquals(Optional.of(PlateWatchService.Verdict.PRINTED), at(12, 1, BARE, PRINTED, BARE));
        assertEquals(Optional.of(PlateWatchService.Verdict.CANNOT_TELL), at(17, 1, UNREADABLE, UNREADABLE));
        assertEquals(Optional.of(PlateWatchService.Verdict.CANNOT_TELL), at(5, 16), "the plate has dropped too far");
        assertEquals(Optional.empty(), at(5, 1));
    }

    /** A farm with one P1S that has just started a print, and no AI. */
    private final class Farm {

        final List<Runnable> started = new ArrayList<>();
        final AtomicBoolean on = new AtomicBoolean(true);
        final AtomicReference<Instant> print = new AtomicReference<>(Instant.now().minusSeconds(60));
        final AtomicBoolean aiOn = new AtomicBoolean();
        final PrintAiService ai = new PrintAiService() {
            @Override
            public boolean isEnabled() {
                return aiOn.get();
            }
        };
        final PlateWatchService watch = new PlateWatchService();

        Farm() {
            final BambuPrinter printer = proxy(BambuPrinter.class, m -> switch (m.getName()) {
                case "getName" -> "P1S";
                case "getModel" -> BambuConst.PrinterModel.P1S;
                default -> throw new UnsupportedOperationException(m.getName());
            });
            watch.printers = proxy(BambuPrinters.class, m -> List.of(printer));
            watch.ai = ai;
            watch.settings = new BedDiffService() {
                @Override
                public boolean isPlateWatch() {
                    return on.get();
                }
            };
            watch.history = new PrintHistoryService() {
                @Override
                public Optional<RunningJob> running(final String name) {
                    return Optional.ofNullable(print.get())
                            .map(t -> new RunningJob("a.3mf", t.atOffset(ZoneOffset.UTC), 1, "test", null));
                }
            };
            watch.executor = (ManagedExecutor) Proxy.newProxyInstance(PlateWatchTest.class.getClassLoader(),
                    new Class<?>[] {ManagedExecutor.class}, (p, m, a) -> {
                        started.add((Runnable) a[0]);
                        return null;
                    });
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(final Class<T> type, final Function<Method, Object> answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, m, a) -> answer.apply(m));
    }

    @Test
    void watchesWithoutAnAiAndOnlyWhileSwitchedOn() {
        final Farm farm = new Farm();
        farm.on.set(false);
        farm.watch.tick();
        assertEquals(0, farm.started.size());
        farm.on.set(true);
        farm.watch.tick();
        farm.watch.tick();
        assertEquals(1, farm.started.size(), "once per print");
    }

    @Test
    void aBarePlateLeavesTheCardWhenThePrintIsOver() {
        final Farm farm = new Farm();
        farm.watch.tick();
        farm.ai.showBarePlate("P1S", "nothing there");
        farm.watch.tick();
        assertTrue(farm.ai.getLastResult("P1S").isPresent(), "still printing");
        farm.print.set(null);
        farm.watch.tick();
        assertTrue(farm.ai.getLastResult("P1S").isEmpty());

        farm.aiOn.set(true);
        farm.ai.showBarePlate("P1S", "nothing there");
        farm.watch.tick();
        assertTrue(farm.ai.getLastResult("P1S").isPresent(), "with an AI the next check replaces it");
    }
}
