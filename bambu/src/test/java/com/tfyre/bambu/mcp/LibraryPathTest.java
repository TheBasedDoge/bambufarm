package com.tfyre.bambu.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** A read-only agent can only ask about files in the library. */
class LibraryPathTest {

    @Test
    void staysInTheLibrary() {
        assertTrue(LibraryTools.inLibrary("Shelf/Panel v2.3mf"));
        for (final String outside : new String[] { "/data/.env", "../.env", "a/../../.env", "C:\\data\\.env", "C:/data/.env", "\\\\pc\\share" }) {
            assertFalse(LibraryTools.inLibrary(outside), outside);
        }
    }
}
