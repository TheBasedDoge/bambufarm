package com.tfyre.bambu.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The .env file holds the farm's only copy of its settings: an edit may change the line it is about, nothing else. */
class EnvFileTest {

    @Test
    void untouchedFileComesBackByteForByte() {
        for (final String text : List.of("", "a=1", "a=1\n", "# note\r\na=1\r\n\r\nb = 2\n", "a=x\\\n  y\nb=1\n", "\n\n#a=1\n", "bad=\\u12\na=1\n")) {
            assertEquals(text, EnvFile.parse(text).render());
        }
    }

    @Test
    void changesOneLineAndKeepsItsLineEnding() {
        final EnvFile f = EnvFile.parse("# farm\na=1\r\nb=2\n#a=9\n");
        f.set("a", "3");
        assertEquals("# farm\na=3\r\nb=2\n#a=9\n", f.render());
    }

    @Test
    void newKeyGoesBesideItsRelatives() {
        final EnvFile f = EnvFile.parse("bambu.printers.p1.ip=1\nbambu.printers.p2.ip=2\nbambu.etsy.shop-id=3\n");
        f.set("bambu.printers.p1.name", "A");
        f.set("quarkus.http.port", "8080");
        assertEquals("bambu.printers.p1.ip=1\nbambu.printers.p1.name=A\nbambu.printers.p2.ip=2\nbambu.etsy.shop-id=3\nquarkus.http.port=8080\n",
                f.render());
    }

    @Test
    void addsAfterALastLineWithoutALineEnding() {
        final EnvFile f = EnvFile.parse("a=1");
        f.set("b", "2");
        assertEquals("a=1\nb=2\n", f.render());
    }

    @Test
    void lastDuplicateCountsAndRemoveTakesAll() {
        final EnvFile f = EnvFile.parse("a=1\na=2\nb=1\n");
        assertEquals(Optional.of("2"), f.get("a"));
        f.set("a", "3");
        assertEquals("a=1\na=3\nb=1\n", f.render());
        f.remove("a");
        assertEquals("b=1\n", f.render());
    }

    @Test
    void findsKeysWrittenAsEnvironmentVariables() {
        final EnvFile f = EnvFile.parse("BAMBU_DARK_MODE=true\n");
        assertEquals(Optional.of("true"), f.get("bambu.dark-mode"));
        f.set("bambu.dark-mode", "false");
        assertEquals("BAMBU_DARK_MODE=false\n", f.render());
    }

    @Test
    void valuesSurviveWritingAndReading() {
        for (final String value : List.of("D:\\backups\\new", " leading", "a#b!c=d:e", "Büro – 1", "tab\tnewline\nend\\", "$2a$12$Gt/P.x", "")) {
            final EnvFile f = EnvFile.parse("");
            f.set("quarkus.log.category.\"com.tfyre\".level", value);
            assertEquals(Optional.of(value), EnvFile.parse(f.render()).get("quarkus.log.category.\"com.tfyre\".level"));
        }
    }
}
