package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tfyre.bambu.printer.BambuConst.PrinterModel;
import org.junit.jupiter.api.Test;

class PrinterFamilyTest {

    @Test
    void eachPrinterTypeRunsOnlyItsOwnSlices() {
        assertEquals("p1", PrinterModel.P1P.gcodeFamily());
        assertEquals("p1", PrinterModel.P1S.gcodeFamily());
        assertEquals("x1", PrinterModel.X1C.gcodeFamily());
        assertEquals("x1", PrinterModel.X1E.gcodeFamily());
        assertEquals("h2d", PrinterModel.H2D.gcodeFamily());
        assertEquals("a1", PrinterModel.A1.gcodeFamily());
        assertEquals("a1mini", PrinterModel.A1MINI.gcodeFamily());
        assertEquals("p1", PrinterModel.UNKNOWN.gcodeFamily());
    }

    @Test
    void sliceMachineCodesMapToTheSameFamilies() {
        assertEquals("p1", PrinterModel.familyOfMachine("C11").orElseThrow().key());
        assertEquals("p1", PrinterModel.familyOfMachine("C12").orElseThrow().key());
        assertEquals("x1", PrinterModel.familyOfMachine("C13").orElseThrow().key());
        assertEquals("x1", PrinterModel.familyOfMachine("BL-P001").orElseThrow().key());
        assertEquals("h2d", PrinterModel.familyOfMachine("O1D").orElseThrow().key());
        assertEquals("a1", PrinterModel.familyOfMachine("N2S").orElseThrow().key());
        assertEquals("a1mini", PrinterModel.familyOfMachine("N1").orElseThrow().key());
        assertEquals("A1 mini", PrinterModel.familyLabel("a1mini"));
    }
}
