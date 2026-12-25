package com.tfyre.bambu.view;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PicturesTest {

    /** With no session at hand, a version that takes the session lock to read the picture fails right here. */
    @Test
    void readsThePictureWithoutTheSessionLock() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        Pictures.of("bed.jpg", () -> new byte[]{1, 2, 3}).getWriter().accept(out, null);
        assertArrayEquals(new byte[]{1, 2, 3}, out.toByteArray());
    }

    @Test
    void aMissingPictureIsEmptyNotAnError() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        Pictures.of("bed.jpg", () -> null).getWriter().accept(out, null);
        assertEquals(0, out.size());
    }
}
