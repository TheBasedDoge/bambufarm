package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class TrayNumberTest {

    @Test
    void anAmsHtTrayIs128NotItsTelemetryKey() {
        assertEquals(128, BambuConst.trayNumber(512));
        assertEquals(129, BambuConst.trayNumber(516));
        assertEquals(512, BambuConst.trayKey(128));
        for (final int same : new int[] {0, 5, 15, BambuConst.AMS_TRAY_VIRTUAL}) {
            assertEquals(same, BambuConst.trayNumber(same));
            assertEquals(same, BambuConst.trayKey(same));
        }
    }

    @Test
    void filamentsArePerPlateAndKeepRepeats() {
        final String xml = """
                <config><plate><metadata key="index" value="1"/><filament id="1" type="PETG" color="#000"/></plate>
                <plate><metadata key="index" value="4"/><filament id="3" type="HIPS" color="#111"/>
                <filament id="1" type="ASA" color="#000"/><filament id="2" type="ASA" color="#888"/></plate></config>""";
        assertEquals(List.of(new LibraryFileInfo.PlateFilamentInfo(1, "PETG")), LibraryFileInfo.filamentsIn(xml, 1));
        assertEquals(List.of("ASA", "ASA", "HIPS"),
                LibraryFileInfo.filamentsIn(xml, 4).stream().map(LibraryFileInfo.PlateFilamentInfo::type).toList());
        assertEquals(List.of(), LibraryFileInfo.filamentsIn(xml, 2));
    }
}
