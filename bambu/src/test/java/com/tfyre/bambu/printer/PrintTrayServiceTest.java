package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.printer.LibraryFileInfo.PlateFilamentInfo;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** "Print Again" must not feed the ASA part from the PETG in A1 (P1S-3, 2026-12-21). */
class PrintTrayServiceTest {

    private static final Map<Integer, String> P1S3 = Map.of(0, "PETG", 1, "ASA", 2, "PLA", 3, "PLA");
    private static final List<PlateFilamentInfo> ASA = List.of(new PlateFilamentInfo(1, "ASA"));

    private static BambuPrinter.CommandPPF cmd(final boolean ams, final Integer... trays) {
        return new BambuPrinter.CommandPPF("Shelf-Panel-ASA.3mf", 1, ams, false, true, false, false, List.of(trays));
    }

    @Test
    void noTraysMeansTheOneWithTheRightMaterial() {
        assertEquals(List.of(1), PrintTrayService.check(cmd(true), ASA, P1S3, 0).command().orElseThrow().amsMapping());
    }

    @Test
    void keepsItsTraysWhileTheyStillFit() {
        assertEquals(List.of(1), PrintTrayService.check(cmd(true, 1), ASA, P1S3, -1).command().orElseThrow().amsMapping());
        assertEquals(List.of(1), PrintTrayService.check(cmd(true, 1), List.of(), P1S3, -1).command().orElseThrow().amsMapping(),
                "file unknown: what was sent before");
        assertEquals(List.of(2), PrintTrayService.check(cmd(true, 1), ASA, Map.of(1, "PETG", 2, "ASA"), -1).command().orElseThrow().amsMapping(),
                "the spools were swapped since");
    }

    @Test
    void refusesRatherThanGuess() {
        assertTrue(PrintTrayService.check(cmd(true), List.of(), P1S3, 0).command().isEmpty());
        final PrintTrayService.Checked none = PrintTrayService.check(cmd(true), ASA, Map.of(0, "PETG"), 0);
        assertTrue(none.command().isEmpty());
        assertTrue(none.problem().contains("ASA"));
    }

    @Test
    void externalSpoolAndTwoFilaments() {
        assertFalse(PrintTrayService.check(cmd(true), ASA, Map.of(0, "PETG", 254, "ASA"), 0).command().orElseThrow().useAms());
        assertTrue(PrintTrayService.check(cmd(false), ASA, P1S3, 0).command().orElseThrow().amsMapping().isEmpty(), "not using the AMS");
        assertEquals(Optional.of(List.of(1, 1, 128)), PrintTrayService.pick(List.of(new PlateFilamentInfo(1, "ASA"), new PlateFilamentInfo(3, "HIPS")),
                Map.of(0, "ABS-GF", 1, "ASA", 512, "HIPS"), -1));
    }

    @Test
    void aHandPickedTrayIsUsedOrRefusedNeverSwapped() {
        assertEquals(List.of(1), PrintTrayService.checkPicked(cmd(true, 1), ASA, P1S3).command().orElseThrow().amsMapping());
        final PrintTrayService.Checked wrong = PrintTrayService.checkPicked(cmd(true, 0), ASA, P1S3);
        assertTrue(wrong.command().isEmpty());
        assertTrue(wrong.problem().startsWith("A1 holds PETG but the file was sliced for ASA"), wrong.problem());
        assertTrue(PrintTrayService.checkPicked(cmd(true, 0), List.of(), P1S3).command().isPresent(), "file unknown");
    }

    @Test
    void aRunningPrintOnTheWrongMaterialIsNoticed() {
        assertTrue(WrongFilamentService.wrong(ASA, P1S3, 0).isPresent());
        assertTrue(WrongFilamentService.wrong(ASA, P1S3, 1).isEmpty());
        assertTrue(WrongFilamentService.wrong(ASA, P1S3, 255).isEmpty(), "nothing loaded yet");
        assertTrue(WrongFilamentService.wrong(List.of(), P1S3, 0).isEmpty(), "file not in the library");
        final List<PlateFilamentInfo> two = List.of(new PlateFilamentInfo(1, "ASA"), new PlateFilamentInfo(2, "HIPS"));
        assertTrue(WrongFilamentService.wrong(two, Map.of(1, "ASA", 512, "HIPS"), 512).isEmpty(), "the supports' turn");
        assertTrue(WrongFilamentService.wrong(two, Map.of(3, "ABS-GF"), 3).isPresent());
    }

    @Test
    void theLastCommandSurvivesARestart(@TempDir final Path dir) {
        service(dir).remember("P1S-3", cmd(true, 1));
        assertEquals(Optional.of(cmd(true, 1)), service(dir).last("P1S-3"));
        assertTrue(service(dir).last("P1P").isEmpty());
    }

    private static PrintTrayService service(final Path dir) {
        final PrintTrayService s = new PrintTrayService();
        s.mapper = new ObjectMapper();
        s.config = (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> dir.resolve("bambu-maintenance.json").toString());
        s.load();
        return s;
    }
}
