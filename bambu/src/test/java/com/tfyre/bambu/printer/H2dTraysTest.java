package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import com.tfyre.bambu.model.BambuMessage;
import com.tfyre.bambu.model.Print;
import com.tfyre.bambu.printer.LibraryFileInfo.PlateFilamentInfo;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 2026-12-21: the parts' HIPS supports went out as tray "512", nothing objected, and the supports fused. */
class H2dTraysTest {

    private static final Set<Integer> UNITS = Set.of(0, 128);
    private static final Map<Integer, String> LOADED = Map.of(0, "ABS-GF", 1, "ASA", 2, "PETG", 3, "ASA", 512, "HIPS");
    private static final List<PlateFilamentInfo> COVERS = List.of(new PlateFilamentInfo(1, "ASA"), new PlateFilamentInfo(2, "HIPS"));

    /** The shape of what the H2D sent on 2026-12-22, with the nozzle in use and its trays filled in. */
    private static Print h2d(final int state, final long right, final long left) throws InvalidProtocolBufferException {
        final BambuMessage.Builder b = BambuMessage.newBuilder();
        JsonFormat.parser().ignoringUnknownFields().merge("""
                {"print":{"mapping":[1,32768],"ams":{"tray_now":"0"},"device":{"extruder":{"info":[
                {"filam_bak":[],"hnow":0,"id":0,"info":1096,"snow":%d,"spre":65535,"star":0,"stat":0,"temp":9175180},
                {"filam_bak":[],"hnow":1,"id":1,"info":1118,"snow":%d,"spre":1,"star":1,"stat":196608,"temp":9175180}],
                "state":%d}}}}""".formatted(right, left, state), b);
        return b.build().getPrint();
    }

    @Test
    void readsTheTrayInTheNozzleInUse() throws InvalidProtocolBufferException {
        assertEquals(Optional.of(255), BambuPrinterImpl.trayInUse(h2d(0x8002, 65535, 1)), "nothing loaded in the right one yet");
        assertEquals(Optional.of(1), BambuPrinterImpl.trayInUse(h2d(0x8112, 65535, 1)), "ASA from A2");
        assertEquals(Optional.of(512), BambuPrinterImpl.trayInUse(h2d(0x8002, 32768, 1)), "HIPS from the AMS HT, not A1");
        assertEquals(Optional.empty(), BambuPrinterImpl.trayInUse(Print.getDefaultInstance()), "a P1 has no such block");
    }

    @Test
    void readsWhereTheJobFeedsFrom() throws InvalidProtocolBufferException {
        assertEquals(List.of(1, 512), h2d(0x8002, 65535, 1).getMappingList().stream().map(BambuConst::trayKeyOfUnitSlot).toList());
        assertEquals(255, BambuConst.trayKeyOfUnitSlot(65535));
        assertEquals(254, BambuConst.trayKeyOfUnitSlot(254 << 8));
        assertEquals(6, BambuConst.trayKeyOfUnitSlot(1 << 8 | 2), "second AMS, third slot");
    }

    @Test
    void refusesATrayThePrinterDoesNotHave() {
        assertEquals(Optional.of("tray 512"), PrintTrayService.missingTray(List.of(1, 512), UNITS));
        assertEquals(Optional.empty(), PrintTrayService.missingTray(List.of(1, 128), UNITS));
        assertEquals(Optional.of("HT1"), PrintTrayService.missingTray(List.of(1, 128), Set.of(0)), "a P1 without an AMS HT");
        assertEquals(Optional.of("B1"), PrintTrayService.missingTray(List.of(4), Set.of(0)));
        assertEquals(Optional.empty(), PrintTrayService.missingTray(List.of(4, 128), Set.of()), "no AMS report yet");
        assertEquals(Optional.of("tray 512"), PrintTrayService.missingTray(List.of(512), Set.of()), "never a tray");
        assertEquals(Optional.empty(), PrintTrayService.missingTray(List.of(-1, 254, 255), UNITS), "unused, external");
        assertEquals(Optional.empty(), PrintTrayService.missingTray(List.of(), UNITS));
    }

    @Test
    void aWrongPlanIsSeenBeforeTheSupportsStart() {
        assertEquals(Optional.empty(), WrongFilamentService.wrongPlan(COVERS, List.of(1, 512), LOADED, UNITS));
        assertEquals(Optional.of("HIPS is to come from A1, which holds ABS-GF"),
                WrongFilamentService.wrongPlan(COVERS, List.of(1, 0), LOADED, UNITS));
        assertTrue(WrongFilamentService.wrongPlan(List.of(), List.of(1, BambuConst.trayKeyOfUnitSlot(512L << 8)), LOADED, UNITS)
                .orElseThrow().contains("tray 512"), "even for a file that isn't in the library");
        assertEquals(Optional.empty(), WrongFilamentService.wrongPlan(COVERS, List.of(), LOADED, UNITS), "a P1 doesn't say");
        assertEquals(Optional.empty(), WrongFilamentService.wrongPlan(COVERS, List.of(1, 255), LOADED, UNITS), "not used");
    }

    @Test
    void theSupportsTurnIsNotAFalseAlarm() {
        assertEquals(Optional.empty(), WrongFilamentService.wrong(COVERS, LOADED, 512));
        assertTrue(WrongFilamentService.wrong(COVERS, LOADED, 0).orElseThrow().startsWith("A1 holds ABS-GF"));
    }
}
