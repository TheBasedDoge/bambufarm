package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ModelBenchTest {

    @Test
    void positiveIsTheAllClearForBedAndFirstLayerAndTheAlarmForTheRest() {
        assertFalse(ModelBenchService.calledProblem("bed-clear", true));
        assertTrue(ModelBenchService.calledProblem("bed-clear", false));
        assertFalse(ModelBenchService.calledProblem("first-layer", true));
        assertTrue(ModelBenchService.calledProblem("failure", true));
        assertFalse(ModelBenchService.calledProblem("failure", false));
        assertTrue(ModelBenchService.calledProblem("presence", true));
    }
}
