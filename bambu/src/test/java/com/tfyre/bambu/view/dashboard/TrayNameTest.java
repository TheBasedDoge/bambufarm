package com.tfyre.bambu.view.dashboard;

import com.tfyre.bambu.printer.BambuConst;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TrayNameTest {

    @Test
    void namesTraysTheWayTheSlicerDoes() {
        assertEquals("A1", DashboardPrinter.trayName(0, 0));
        assertEquals("B4", DashboardPrinter.trayName(1, 3));
        assertEquals("HT", DashboardPrinter.trayName(128, 0));
        assertEquals("HT2", DashboardPrinter.trayName(129, 0));
        assertEquals("Ext", DashboardPrinter.trayName(BambuConst.AMS_TRAY_UNLOAD, 0));
        assertEquals("Ext", DashboardPrinter.trayName(BambuConst.AMS_TRAY_VIRTUAL, 0));
    }

    @Test
    void aChipSaysTheMaterialNotTheBrand() {
        assertEquals("ASA", DashboardPrinter.material("ASA", "GFB98"));
        assertEquals("PETG", DashboardPrinter.material("", "GFG99"));
    }
}
