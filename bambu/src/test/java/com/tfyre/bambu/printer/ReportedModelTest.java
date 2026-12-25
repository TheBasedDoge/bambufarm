package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tfyre.bambu.printer.BambuConst.PrinterModel;
import com.tfyre.bambu.printer.BambuPrinter.ModuleInfo;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ReportedModelTest {

    private static Optional<PrinterModel> model(final String name, final String project, final String product) {
        return BambuPrinterImpl.reportedModel(List.of(new ModuleInfo("esp32", "p1p", "", "", "Bambu Lab P1P"), new ModuleInfo(name, project, "", "", product)));
    }

    @Test
    void readsBothFirmwareStyles() {
        assertEquals(Optional.of(PrinterModel.H2D), model("ota", "", "Bambu Lab H2D"));
        assertEquals(Optional.of(PrinterModel.P1S), model("ota", "P1S", null));
        assertEquals(Optional.of(PrinterModel.P1S), model("ota", "p1s", "Something new"));
    }

    @Test
    void saysNothingWhenThePrinterDoesNot() {
        assertEquals(Optional.empty(), BambuPrinterImpl.reportedModel(List.of()));
        assertEquals(Optional.empty(), model("ota", "", ""));
        assertEquals(Optional.empty(), model("ota", "unknown", null));
        assertEquals(Optional.empty(), model("mc", "p1s", "Bambu Lab P1S"));
    }
}
