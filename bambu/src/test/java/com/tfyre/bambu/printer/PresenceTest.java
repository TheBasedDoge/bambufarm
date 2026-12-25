package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import com.tfyre.bambu.model.BambuMessage;
import com.tfyre.bambu.model.Print;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 2026-12-23: "nothing on the plate" for two parts that had been seen on it all night. */
class PresenceTest {

    /** Whether a job with these answers in order (E = empty, s = part seen) ever raises the alert. */
    private static boolean alerts(final String answers) {
        final List<Boolean> soFar = new ArrayList<>();
        for (final char c : answers.toCharArray()) {
            soFar.add(c == 'E');
            if (PrintAiService.nothingPrinted(soFar)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void twoBadAnswersLateInAPrintAreNotAClog() {
        assertFalse(alerts("ssssssEsssEsE"), "P1S-2, 22:24 to 09:54");
        assertFalse(alerts("sssssssssssssssEsEssssss"), "H2D, 02:09 to 09:39");
    }

    @Test
    void aPlateThatWasNeverPrintedOnStillAlerts() {
        assertTrue(alerts("EE"));
        assertTrue(alerts("sEE"), "one wrong 'seen' doesn't hide a clog");
        assertTrue(alerts("EsE"));
        assertFalse(alerts("E"), "one answer is never enough");
        assertFalse(alerts("Es"));
    }

    private static Print print(final String json) throws InvalidProtocolBufferException {
        final BambuMessage.Builder b = BambuMessage.newBuilder();
        JsonFormat.parser().ignoringUnknownFields().merge("{\"print\":" + json + "}", b);
        return b.build().getPrint();
    }

    @Test
    void temperaturesFollowTheSmallMessages() throws InvalidProtocolBufferException {
        BambuPrinter.Temps t = BambuPrinterImpl.mergeTemps(BambuPrinter.Temps.UNKNOWN,
                print("{\"nozzle_temper\":171.2,\"bed_temper\":55}"));
        t = BambuPrinterImpl.mergeTemps(t, print("{\"nozzle_temper\":220.4}"));
        t = BambuPrinterImpl.mergeTemps(t, print("{\"mc_percent\":72}"));
        assertEquals(220.4, t.nozzle());
        assertEquals(55, t.bed());
        assertEquals(null, t.chamber());
    }

    @Test
    void anH2dShowsTheNozzleInUse() throws InvalidProtocolBufferException {
        // 40 degrees in nozzle 0, 220 in nozzle 1, and the plain field naming the idle one
        final String json = "{\"nozzle_temper\":40,\"device\":{\"extruder\":{\"info\":[{\"id\":0,\"temp\":40},"
                + "{\"id\":1,\"temp\":%d}],\"state\":%d}}}";
        BambuPrinter.Temps t = BambuPrinterImpl.mergeTemps(BambuPrinter.Temps.UNKNOWN,
                print(json.formatted(220L << 16 | 220L, 0x8112)));
        assertEquals(220, t.nozzle());
        t = BambuPrinterImpl.mergeTemps(t, print("{\"nozzle_temper\":41}"));
        assertEquals(220, t.nozzle(), "the plain field can't say which nozzle it means");
        assertEquals(40, BambuPrinterImpl.mergeTemps(t, print(json.formatted(220L, 0x8002))).nozzle());
    }
}
