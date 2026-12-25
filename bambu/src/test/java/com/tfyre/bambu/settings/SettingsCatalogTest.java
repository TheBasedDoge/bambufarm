package com.tfyre.bambu.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.settings.SettingsCatalog.Kind;
import com.tfyre.bambu.settings.SettingsCatalog.Setting;
import io.smallrye.config.ConfigMappings;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class SettingsCatalogTest {

    /** The whole point of the page: the list matches what the config library itself says the app reads. */
    @Test
    void listsEveryOptionTheAppReads() {
        final Set<String> expected = ConfigMappings.getProperties(ConfigMappings.ConfigClass.configClass(com.tfyre.bambu.BambuConfig.class))
                .keySet().stream().filter(k -> !k.startsWith(SettingsCatalog.PREHEAT)).collect(Collectors.toCollection(TreeSet::new));
        final Set<String> listed = Stream.of(
                SettingsCatalog.APP.stream().map(Setting::key),
                SettingsCatalog.PRINTER.stream().map(s -> "bambu.printers.*." + s.key()),
                SettingsCatalog.USER.stream().map(s -> "bambu.users.*." + s.key()))
                .flatMap(s -> s).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(expected, listed);
    }

    @Test
    void textTableNamesOnlyRealOptions() {
        final Set<String> known = Stream.of(
                Stream.concat(SettingsCatalog.APP.stream(), SettingsCatalog.SERVER.stream()).map(Setting::key),
                SettingsCatalog.PRINTER.stream().map(s -> "printer:" + s.key()),
                SettingsCatalog.USER.stream().map(s -> "user:" + s.key()))
                .flatMap(s -> s).collect(Collectors.toSet());
        assertEquals(List.of(), SettingsText.keys().stream().filter(k -> !known.contains(k)).toList());
    }

    @Test
    void everySecretIsTreatedAsOne() {
        final Set<String> secrets = SettingsCatalog.APP.stream().filter(Setting::secret).map(Setting::key).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(new TreeSet<>(Set.of("bambu.cloud.token", "bambu.desktop.token", "bambu.ebay.client-secret", "bambu.etsy.shared-secret",
                "bambu.mcp.control-token", "bambu.mcp.lite-token", "bambu.mcp.read-token", "bambu.mediamtx-api-pass",
                "bambu.notifications.mqtt.password", "bambu.notifications.webhook-url")), secrets);
        assertTrue(SettingsCatalog.isSecret("bambu.printers.p1.access-code", "1"));
        assertTrue(SettingsCatalog.isSecret("bambu.users.\"a.b\".password", "1"));
        assertTrue(SettingsCatalog.isSecret("bambu.usps.client-secret", "1"));
        assertTrue(SettingsCatalog.isSecret("bambu.notifications.mqtt.url", "tcp://me:pw@10.0.0.1:1883"));
        assertFalse(SettingsCatalog.isSecret("bambu.notifications.mqtt.url", "tcp://10.0.0.1:1883"));
        assertFalse(SettingsCatalog.isSecret("bambu.etsy.token-file", "x.json"));
        assertTrue(SettingsCatalog.isSecret("BAMBU_PRINTERS_P1_ACCESS_CODE", null));
        assertTrue(SettingsCatalog.isSecret("BAMBU_NOTIFICATIONS_WEBHOOK_URL", null));
        assertTrue(SettingsCatalog.isSecret("BAMBU_MEDIAMTX_API_PASS", null));
    }

    @Test
    void readsKindsAndDefaults() {
        assertEquals(Kind.DURATION, SettingsCatalog.find("bambu.auto-start-settle").orElseThrow().kind());
        assertEquals("3m", SettingsCatalog.find("bambu.auto-start-settle").orElseThrow().defaultValue());
        assertEquals(Kind.CHOICE, SettingsCatalog.find("bambu.printers.p1.model").orElseThrow().kind());
        assertTrue(SettingsCatalog.find("bambu.printers.p1.ip").orElseThrow().required());
        assertFalse(SettingsCatalog.find("bambu.printers.p1.name").orElseThrow().required());
    }

    @Test
    void entryIds() {
        assertEquals(Optional.of("p1"), SettingsCatalog.entryId("bambu.printers.p1.stream.url", SettingsCatalog.PRINTERS));
        assertEquals(Optional.of("\"a.b\""), SettingsCatalog.entryId("bambu.users.\"a.b\".role", SettingsCatalog.USERS));
        assertEquals(Optional.empty(), SettingsCatalog.entryId("bambu.etsy.shop-id", SettingsCatalog.USERS));
    }
}
