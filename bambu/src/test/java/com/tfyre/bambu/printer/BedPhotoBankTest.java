package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tfyre.bambu.BambuConfig;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Random;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Empty-bed photos by height: a height that was photographed matches, a part or an unknown height doesn't. */
class BedPhotoBankTest {

    @TempDir
    Path dir;
    private BedPhotoBank bank;

    @BeforeEach
    void setUp() throws Exception {
        Files.writeString(dir.resolve("bambu-bed-diff.json"), "{\"enabled\":true,\"crop.printer.P1.left\":0.05,\"crop.printer.P1.right\":0.95,"
                + "\"crop.printer.P1.top\":0.3,\"crop.printer.P1.bottom\":1.0}");
        bank = open();
    }

    private BedPhotoBank open() {
        final BambuConfig config = (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(),
                new Class<?>[] { BambuConfig.class }, (p, m, a) -> switch (m.getName()) {
                    case "maintenanceFile" -> dir.resolve("bambu-maintenance.json").toString();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        final BedPhotoBank b = new BedPhotoBank();
        b.config = config;
        b.mapper = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        b.bedDiff = new BedDiffService();
        b.bedDiff.config = config;
        b.bedDiff.mapper = b.mapper;
        b.bedDiff.load();
        return b;
    }

    /** A plate parked {@code y} pixels down the frame, with camera noise, and a part on it if asked. */
    private static byte[] bed(final int y, final boolean part, final long noise) throws Exception {
        final BufferedImage img = new BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = img.createGraphics();
        g.setColor(new Color(40, 45, 80));
        g.fillRect(0, 0, 640, 360);
        g.setColor(new Color(120, 105, 100));
        g.fillPolygon(new int[] {120, 330, 610, 420}, new int[] {y + 90, y, y + 60, y + 220}, 4);
        g.setColor(Color.WHITE);
        g.fillRect(400, y + 12, 70, 10);
        if (part) {
            g.setColor(new Color(15, 15, 18));
            g.fillOval(260, y + 40, 170, 110);
        }
        g.dispose();
        final Random r = new Random(noise);
        for (int i = 0; i < 20_000; i++) {
            final int px = r.nextInt(640);
            final int py = r.nextInt(360);
            final int v = Math.min(255, (img.getRGB(px, py) & 0xFF) + r.nextInt(30));
            img.setRGB(px, py, v << 16 | v << 8 | v);
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    @Test
    void anEmptyBedMatchesOnlyOnceItsHeightIsPhotographed() throws Exception {
        assertTrue(bank.closest("P1", bed(120, false, 1)).isEmpty(), "no photos: no opinion");
        assertTrue(bank.add("P1", bed(120, false, 1), "reference"));

        assertTrue(bank.closest("P1", bed(120, false, 2)).orElseThrow().match());
        assertFalse(bank.closest("P1", bed(185, false, 3)).orElseThrow().match(), "parked lower: says nothing");
        assertTrue(bank.add("P1", bed(185, false, 3), "hand"));
        assertTrue(bank.closest("P1", bed(185, false, 4)).orElseThrow().match());
        assertTrue(bank.closest("P1", bed(120, false, 5)).orElseThrow().match(), "the first height still matches");

        assertFalse(bank.closest("P1", bed(120, true, 6)).orElseThrow().match(), "a part is not an empty bed");
        assertFalse(bank.closest("P1", bed(185, true, 7)).orElseThrow().match());
    }

    @Test
    void oneHeightIsKeptOnceAndTheOldestUnusedGoesFirst() throws Exception {
        assertTrue(bank.add("P1", bed(120, false, 1), "reference", Instant.ofEpochMilli(1_797_000_000_000L)));
        assertFalse(bank.add("P1", bed(120, false, 9), "hand"), "same height");
        assertEquals(1, bank.photos("P1").size());
        final String first = bank.photos("P1").get(0).id();
        assertTrue(bank.image("P1", first).isPresent());
        assertTrue(bank.image("P1", "../../bambu-bed-diff.json").isEmpty(), "only photos");
        bank.remove("P1", first);
        assertTrue(bank.photos("P1").isEmpty());
    }

    private void check(final byte[] frame, final Boolean aiClear, final double livePixel) {
        bank.record("P1", bank.closest("P1", frame).orElseThrow(), aiClear, livePixel, true);
    }

    @Test
    void keepsWhatThePhotosChanged() throws Exception {
        bank.add("P1", bed(185, false, 1), "hand");
        check(bed(185, false, 2), true, 6.36);
        check(bed(185, true, 3), false, 7.1);
        check(bed(185, false, 4), false, 6.36);
        check(bed(185, true, 5), true, 7.0);

        final var kept = open().trials(); // survives a restart
        assertEquals(4, kept.size());
        assertFalse(kept.get(0).unblocked(), "P1S, 2026-12-22: the AI called a bed with a box on it clear");
        assertTrue(kept.get(1).disagreesWithAi());
        assertFalse(kept.get(2).unblocked(), "a part on the bed");
        assertTrue(kept.get(3).unblocked(), "refused by the one-photo check, matches an empty photo");
    }

    @Test
    void theMatchLimitCanBeSetAndEarlierChecksKeepTheirOwn() throws Exception {
        assertEquals(2.5, bank.bedDiff.getPhotoMatch());
        bank.add("P1", bed(185, false, 1), "hand");
        byte[] lower = null;
        for (int y = 184; y > 120 && lower == null; y--) {
            final double mean = bank.closest("P1", bed(y, false, 2)).orElseThrow().mean();
            lower = mean > 2.6 && mean < 4.9 ? bed(y, false, 2) : null;
        }
        check(lower, true, 6.36);
        bank.bedDiff.setPhotoMatch(5);
        check(lower, true, 6.36);

        final BedPhotoBank again = open(); // survives a restart
        assertEquals(5, again.bedDiff.getPhotoMatch());
        assertTrue(again.trials().get(0).match());
        assertFalse(again.trials().get(1).match());

        bank.bedDiff.setPhotoMatch(80);
        assertEquals(2.5, open().bedDiff.getPhotoMatch(), "a limit that can't be right is not used");
    }

    @Test
    void checksFromBeforeTheLimitCouldBeSetStillCount() throws Exception {
        Files.writeString(dir.resolve("bambu-bed-bank-trials.json"), "[{\"at\":\"2026-12-22T12:00:00Z\",\"printer\":\"P1\",\"aiClear\":true,"
                + "\"livePixel\":6.36,\"pixelBlocked\":true,\"bank\":0.6,\"photo\":\"1797894849571-hand.jpg\",\"photos\":3}]");
        assertTrue(open().trials().get(0).unblocked());
    }

    @Test
    void switchedOffKeepsThePhotosAndAddsNone() throws Exception {
        assertTrue(bank.bedDiff.isPhotoBank());
        bank.add("P1", bed(120, false, 1), "reference");
        bank.bedDiff.setPhotoBank(false);
        assertFalse(bank.add("P1", bed(185, false, 3), "hand"));
        assertEquals(1, open().photos("P1").size());
        assertFalse(open().bedDiff.isPhotoBank());
    }

    @Test
    void aReadingThatSaysNothingDoesNotStartAPrintUnlessAsked() {
        final BedDiffService diff = bank.bedDiff;
        assertTrue(diff.whyUntrustworthy(new BedDiffService.Measurement(5.44, 9, 9)).isPresent(), "a ring adapter, 2026-12-17");
        assertTrue(diff.whyUntrustworthy(new BedDiffService.Measurement(1.6, 3, 3)).isEmpty(), "matches the reference");
        diff.setStrict(false);
        assertTrue(diff.whyUntrustworthy(new BedDiffService.Measurement(5.44, 9, 9)).isEmpty());
    }
}
