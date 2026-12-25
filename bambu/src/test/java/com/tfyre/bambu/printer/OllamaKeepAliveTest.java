package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class OllamaKeepAliveTest {

    @Test
    void numbersGoAsSecondsDurationsAsText() {
        assertEquals(-1, OllamaService.keepAliveValue("-1"));
        assertEquals(3600, OllamaService.keepAliveValue(" 3600 "));
        assertEquals("1h", OllamaService.keepAliveValue("1h"));
        assertEquals("30m", OllamaService.keepAliveValue("30m"));
    }
}
