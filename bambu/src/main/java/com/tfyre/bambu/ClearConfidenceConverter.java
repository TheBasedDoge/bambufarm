package com.tfyre.bambu;

import io.quarkus.logging.Log;
import org.eclipse.microprofile.config.spi.Converter;

/**
 * Reads {@code bambu.ollama.clear-confidence}. This number decides whether a print may start on a bed, so anything that
 * isn't a whole number from 0 to 100 counts as the safe default instead of stopping the app or letting more through.
 */
public class ClearConfidenceConverter implements Converter<Integer> {

    /** Below this, a print could start on top of a part that is still on the bed. */
    public static final int SAFE = 90;

    @Override
    public Integer convert(final String value) {
        if (value == null || value.isBlank()) {
            return SAFE;
        }
        try {
            final int result = Integer.parseInt(value.strip());
            if (result >= 0 && result <= 100) {
                return result;
            }
        } catch (NumberFormatException ex) {
            // below
        }
        Log.warnf("bambu.ollama.clear-confidence has to be a whole number from 0 to 100, using %d", SAFE);
        return SAFE;
    }
}
