package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The bed counts as clear only when the whole photo and the cut-out plate both look clear. */
class BedQuestionTest {

    private static final byte[] FULL = {1};
    private static final byte[] CROP = {2};

    /** Answers "c" clear, "p" part, "-" nothing; {@code asked} keeps which picture and prompt went out. */
    private static final class Fake extends OllamaService {

        private final char full;
        private final char crop;
        private final List<String> asked = new ArrayList<>();

        Fake(final String answers) {
            full = answers.charAt(0);
            crop = answers.charAt(1);
        }

        @Override
        public Probe probe(final List<byte[]> images, final String prompt, final String positiveKeyword, final Optional<String> context,
                final String model, final Optional<Boolean> think, final Duration timeout) {
            final boolean whole = images.get(0) == FULL;
            asked.add((whole ? "full" : "crop") + (prompt.contains("A TALL PART") ? "+tall" : ""));
            final char a = whole ? full : crop;
            return new Probe(a == '-' ? Optional.empty() : Optional.of(new AiResult(a == 'c', Severity.OK, whole ? "full" : "crop")), "", 5, null);
        }

        Optional<AiResult> ask() {
            return probeBed(FULL, CROP, "Is there a part?\n\nABOUT THE BED: flat.", Optional.empty(), "m", Optional.empty(), Duration.ZERO).result();
        }
    }

    @Test
    void bothHaveToSayClear() {
        final Fake clear = new Fake("cc");
        assertTrue(clear.ask().orElseThrow().positive());
        assertEquals(List.of("full+tall", "crop"), clear.asked);

        assertFalse(new Fake("cp").ask().orElseThrow().positive(), "a flat part the whole photo missed");
        assertEquals("crop", new Fake("cp").ask().orElseThrow().description(), "says what was seen");

        final Fake box = new Fake("pc");
        assertFalse(box.ask().orElseThrow().positive(), "the box the cut-out missed");
        assertEquals(1, box.asked.size(), "a part is a part: no second question");
    }

    @Test
    void noAnswerIsNotClear() {
        assertTrue(new Fake("-c").ask().isEmpty());
        assertTrue(new Fake("c-").ask().isEmpty());
    }

    @Test
    void theTallPartLineGoesIntoAnyPrompt() {
        assertTrue(AiPromptService.forFullPhoto(AiPromptService.PromptType.BED_CLEAR.defaultPrompt()).contains("machine.\n\nABOUT THE BED:"));
        assertTrue(AiPromptService.forFullPhoto("Is it empty?").endsWith("machine.\n\nIs it empty?"));
    }
}
