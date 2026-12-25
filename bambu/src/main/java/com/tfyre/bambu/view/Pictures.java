package com.tfyre.bambu.view;

import com.vaadin.flow.server.StreamResource;
import java.io.OutputStream;
import java.util.function.Supplier;

/**
 * Pictures that are read from disk when the browser asks for them.
 * <p>
 * {@code new StreamResource(name, () -> inputStream)} makes the stream while holding the session lock, so every photo
 * being read off the disk held up whatever was clicked next: with twenty bed photos on the page a tab took 4 seconds
 * to open (2026-12-21). The writer form used here runs without the lock.
 */
final class Pictures {

    private Pictures() {
    }

    /** @param bytes called on a request thread without the session lock - it must not touch components */
    static StreamResource of(final String file, final Supplier<byte[]> bytes) {
        return new StreamResource(file, (final OutputStream out, final com.vaadin.flow.server.VaadinSession session) -> {
            final byte[] b = bytes.get();
            if (b != null) {
                out.write(b);
            }
        });
    }
}
