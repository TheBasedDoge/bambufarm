package com.tfyre.bambu.printer;

import static com.tfyre.bambu.printer.CameraRelayService.Action.CHECK_CERTIFICATE;
import static com.tfyre.bambu.printer.CameraRelayService.Action.LEAVE;
import static com.tfyre.bambu.printer.CameraRelayService.Action.NOTHING;
import static com.tfyre.bambu.printer.CameraRelayService.Action.SET;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tfyre.bambu.printer.MediamtxRelayClient.Live;
import com.tfyre.bambu.printer.MediamtxRelayClient.Path;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CameraRelayTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final String SOURCE = CameraRelayService.source("bblp", "CODE1", "192.168.1.50");
    private static final Optional<Live> PICTURE = Optional.of(new Live(true, true));
    private static final Optional<Live> NO_PICTURE = Optional.of(new Live(false, true));

    private static Optional<Path> has(final String source) {
        return Optional.of(new Path(source, "ab12", false));
    }

    private static CameraRelayService.Action decide(final Optional<Path> has, final Optional<Live> live, final Integer waitingSeconds) {
        return CameraRelayService.decide(SOURCE, has, live, waitingSeconds == null ? null : NOW.minusSeconds(waitingSeconds), NOW);
    }

    @Test
    void anAccessCodeCantBreakOutOfTheAddress() {
        assertEquals("rtsps://bblp:CODE1@192.168.1.50:322/streaming/live/1", SOURCE);
        assertEquals("rtsps://bblp:a%2Fb%40c%20d@192.168.1.50:322/streaming/live/1", CameraRelayService.source("bblp", "a/b@c d", "192.168.1.50"));
    }

    @Test
    void aCameraWithAPictureIsNeverTouched() {
        assertEquals(NOTHING, decide(has(SOURCE), PICTURE, null));
        assertEquals(NOTHING, decide(has(SOURCE), PICTURE, 3600));
    }

    @Test
    void anUnknownOrChangedPrinterGoesInRightAway() {
        assertEquals(SET, decide(Optional.empty(), Optional.empty(), null));
        assertEquals(SET, decide(has(SOURCE.replace("CODE1", "OLD")), NO_PICTURE, null));
        assertEquals(SET, decide(has(SOURCE.replace("1.50", "1.51")), PICTURE, null));
    }

    @Test
    void aPrinterThatIsOffIsntTriedEveryTime() {
        assertEquals(NOTHING, decide(Optional.empty(), Optional.empty(), 10));
        assertEquals(SET, decide(Optional.empty(), Optional.empty(), 40));
    }

    @Test
    void noPictureForAWhileMeansLookingAtTheCertificate() {
        assertEquals(NOTHING, decide(has(SOURCE), NO_PICTURE, null));
        assertEquals(NOTHING, decide(has(SOURCE), NO_PICTURE, 20));
        assertEquals(CHECK_CERTIFICATE, decide(has(SOURCE), NO_PICTURE, 40));
        assertEquals(NOTHING, decide(Optional.of(new Path(SOURCE, "ab12", true)), NO_PICTURE, 40));
    }

    @Test
    void whatSomeoneSetUpByHandStays() {
        assertEquals(LEAVE, decide(has("publisher"), NO_PICTURE, null));
        assertEquals(LEAVE, decide(has("rtsp://go2rtc:8554/x1"), NO_PICTURE, 3600));
        assertEquals(LEAVE, decide(Optional.empty(), Optional.of(new Live(true, false)), null));
    }

    @Test
    void aRelayErrorDoesntQuoteTheAccessCode() {
        assertEquals("{\"error\":\"'rtsps://192.168.1.50 x' is not a valid URL\"}",
                MediamtxRelayClient.brief("{\"error\":\"'rtsps://bblp:CODE1@192.168.1.50 x' is not a valid URL\"}"));
    }
}
