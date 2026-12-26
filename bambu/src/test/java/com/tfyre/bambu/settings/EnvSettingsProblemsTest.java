package com.tfyre.bambu.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A settings file that gets past this check is one the app starts with, so every way to break a start belongs here. */
class EnvSettingsProblemsTest {

    private static final String GOOD = """
            bambu.printers.printer1.device-id=01P00A000000001
            bambu.printers.printer1.access-code=12345678
            bambu.printers.printer1.ip=192.168.1.31
            bambu.users.admin.password=$2a$12$GtP15HEGIhqNdeKh2tFguOAg92B3cPdCh91rj7hklM7aSOuTMh1DC
            bambu.users.admin.role=admin
            """;

    @TempDir
    Path dir;

    private List<String> problems(final String extra) throws IOException {
        return problems(GOOD + extra, Map.of());
    }

    private List<String> problems(final String text, final Map<String, String> literals) throws IOException {
        return EnvSettingsService.problems(Files.writeString(dir.resolve(".env.new"), text), literals);
    }

    @Test
    void acceptsAWorkingFile() throws IOException {
        assertEquals(List.of(), problems("bambu.usps.client-id=old\nbambu.printers.printer1.model=p1s\nbambu.etsy.poll-interval=5m\n"
                + "bambu.printers.printer1.stream.url=http://${bambu.printers.printer1.ip}/x\nbambu.digest-cron=0 0 7 * * ?\n"
                + "bambu.printers.printer1.tasmota=http://192.168.1.50\nbambu.live-view-url=/_camerastream/\n"));
    }

    @Test
    void refusesWhatWouldStopAStart() throws IOException {
        for (final String bad : List.of("bambu.printers.printer2.ip=1.2.3.4", "bambu.printers.printer1.model=p9", "bambu.ollama.timeout=soon",
                "bambu.move-xy=fast", "bambu.digest-cron=7am", "quarkus.http.port=99999", "bambu.dark-mode=maybe", "bambu.etsy.poll-interval=0s",
                "bambu.ollama.url=${not.set}", "bambu.ollama.url=192.168.1.9:11434", "bambu.notifications.webhook-format=slack",
                "quarkus.http.limits.max-body-size=big", "bambu.preheat[0].name=PLA", "bambu.users.admin.role=normal")) {
            assertFalse(problems(bad + "\n").isEmpty(), bad);
        }
    }

    /** By hand, anything can end up in the file. The app must still start, and with the safe value. */
    @Test
    void anUnreadableBedConfidenceCountsAsNinety() throws IOException {
        for (final String value : List.of("", "abc", "101")) {
            final Path env = Files.writeString(dir.resolve("c.env"), GOOD + "bambu.ollama.clear-confidence=" + value + "\n");
            assertEquals(90, EnvSettingsService.load(env).ollama().clearConfidence(), value);
        }
        assertEquals(90, EnvSettingsService.load(Files.writeString(dir.resolve("c.env"), GOOD)).ollama().clearConfidence());
        assertEquals(1, problems("bambu.ollama.clear-confidence=101\n").size());
        assertEquals(List.of(), problems("bambu.ollama.clear-confidence=70\n"));
    }

    @Test
    void refusesATimeZoneNobodyKnows() throws IOException {
        assertEquals(1, problems("bambu.time-zone=New York\n").size());
        assertEquals(List.of(), problems("bambu.time-zone=America/New_York\n"));
    }

    @Test
    void refusesLosingTheLastAdmin() throws IOException {
        final String nobody = GOOD.replaceAll("bambu.users.*\n", "");
        assertEquals(1, problems(nobody, Map.of()).size());
        assertEquals(List.of(), problems(nobody + "bambu.auto-login=true\n", Map.of()));
    }

    /** The app runs in the folder that holds the current .env; what a save takes out of it must still count as gone. */
    @Test
    void doesNotReadTheCurrentFileAsWell() throws IOException {
        Files.writeString(dir.resolve(".env"), GOOD);
        final String before = System.setProperty("user.dir", dir.toString());
        try {
            assertEquals(1, problems(GOOD.replaceAll("bambu.users.*\n", ""), Map.of()).size());
        } finally {
            System.setProperty("user.dir", before);
        }
    }

    @Test
    void refusesDuplicatePrinters() throws IOException {
        final String second = "bambu.printers.b.ip=1.2.3.4\nbambu.printers.b.access-code=1\nbambu.printers.b.device-id=";
        assertEquals(List.of(), problems(second + "X\n"));
        assertEquals(1, problems(second + "01p00a000000001\n").size());
        assertEquals(1, problems(second + "X\nbambu.printers.b.name=printer1\n").size());
    }

    /** The config library lists a user with capitals in the name a second time, in lower case; that's still one user. */
    @Test
    void capitalsInAUserNameAreNotASecondUser() throws IOException {
        final String capitals = GOOD.replace("users.admin", "users.Admin");
        assertEquals(List.of(), problems(capitals, Map.of()));
        assertEquals(1, problems(capitals + "bambu.users.admin.password=x\nbambu.users.admin.role=normal\n", Map.of()).size());
    }

    @Test
    void passwordsMayHoldAnyCharacter() throws IOException {
        for (final String value : List.of("$2a$12$abc", "pa${ss}word", "a$$b", "$", "end\\", "#x y=z", "${a", "a$${b}c")) {
            final EnvFile f = EnvFile.parse(GOOD);
            f.set("bambu.etsy.shared-secret", EnvSettingsService.escapeReferences(value));
            assertEquals(List.of(), problems(f.render(), Map.of("bambu.etsy.shared-secret", value)), value);
        }
    }

    /** The one spelling the file format has no way to write. Better refused than saved as a different password. */
    @Test
    void refusesTheOneItCannotStore() throws IOException {
        final EnvFile f = EnvFile.parse(GOOD);
        f.set("bambu.etsy.shared-secret", EnvSettingsService.escapeReferences("\\${x}"));
        assertFalse(problems(f.render(), Map.of("bambu.etsy.shared-secret", "\\${x}")).isEmpty());
    }

    @Test
    void messagesNameTheOption() throws IOException {
        assertEquals(List.of("Web server and log: Port must be a port number from 1 to 65535."), problems("quarkus.http.port=0\n"));
        assertEquals(List.of("AI checks: Time limit per check must be a time such as 30s, 5m or 1h."), problems("bambu.ollama.timeout=soon\n"));
        assertEquals(List.of("printer2: Access code is required.", "printer2: Serial number is required."),
                problems("bambu.printers.printer2.ip=1.2.3.4\n").stream().sorted().toList());
    }
}
