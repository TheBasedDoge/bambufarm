package com.tfyre.bambu.settings;

import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.FarmTimeZone;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.BambuConst.PrinterModel;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Every option the app reads from {@code .env}, found by walking {@link BambuConfig} itself: an option added there
 * shows up on the settings pages without anyone remembering to add it. {@link SettingsText} only supplies nicer
 * names and explanations.
 */
public final class SettingsCatalog {

    public enum Kind {
        TOGGLE, WHOLE_NUMBER, NUMBER, DURATION, CHOICE, TIME_ZONE, TEXT, SECRET
    }

    public enum Group {
        GENERAL("General"),
        CAMERAS("Cameras"),
        PRINTING("Printing"),
        AI("AI checks"),
        ALERTS("Alerts"),
        ETSY("Etsy"),
        EBAY("eBay"),
        CLOUD("Bambu Cloud"),
        AGENTS("Agents and desktop feed"),
        FILES("Files and backup"),
        SERVER("Web server and log");

        private final String label;

        Group(final String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * One option.
     *
     * @param key          full name in {@code .env}; for {@link #PRINTER} and {@link #USER}, relative to the entry
     * @param defaultValue what applies when it isn't set, null when nothing does
     * @param required     must have a value (only inside a printer or a user)
     */
    public record Setting(String key, Kind kind, String defaultValue, boolean required, List<String> choices, Group group,
            String label, String help) {

        public boolean secret() {
            return kind == Kind.SECRET;
        }
    }

    public static final String PRINTERS = "bambu.printers.";
    public static final String USERS = "bambu.users.";
    public static final String PREHEAT = "bambu.preheat";
    /** The one option where a wrong number can start a print on top of a part, so the page asks before saving a low one. */
    public static final String CLEAR_CONFIDENCE = "bambu.ollama.clear-confidence";

    private static final Pattern SECRET = Pattern.compile(
            "(?i)(access[-_]code|token|secret|password|passwd|[-_]pass|webhook[-_]url|api[-_.]?key)$");

    private static final Map<String, List<String>> CHOICES = Map.of(
            "bambu.notifications.webhook-format", List.of("json", "discord", "ntfy"),
            "role", List.of(SystemRoles.ROLE_ADMIN, SystemRoles.ROLE_NORMAL),
            "model", Arrays.stream(PrinterModel.values()).map(PrinterModel::getModel).toList(),
            "quarkus.http.insecure-requests", List.of("enabled", "redirect", "disabled"));

    /** The app's own options, without the printers, users and preheat presets, which are lists of entries. */
    public static final List<Setting> APP = ordered(walk(BambuConfig.class, "bambu."), "");
    /** The options of one printer, relative to {@code bambu.printers.<id>.} */
    public static final List<Setting> PRINTER = ordered(walk(BambuConfig.Printer.class, ""), "printer:");
    /** The options of one user, relative to {@code bambu.users.<name>.} */
    public static final List<Setting> USER = ordered(walk(BambuConfig.User.class, ""), "user:");
    /** The web server and log options the README documents. They belong to Quarkus, so there is nothing to walk. */
    public static final List<Setting> SERVER = List.of(
            server("quarkus.http.host", Kind.TEXT),
            server("quarkus.http.port", Kind.WHOLE_NUMBER),
            server("quarkus.http.limits.max-body-size", Kind.TEXT),
            server("quarkus.http.http2", Kind.TOGGLE),
            server("quarkus.http.ssl-port", Kind.WHOLE_NUMBER),
            server("quarkus.http.insecure-requests", Kind.CHOICE),
            server("quarkus.http.ssl.certificate.files", Kind.TEXT),
            server("quarkus.http.ssl.certificate.key-files", Kind.TEXT),
            server("quarkus.http.ssl.certificate.key-store-file", Kind.TEXT),
            server("quarkus.http.ssl.certificate.key-store-password", Kind.SECRET),
            server("quarkus.log.file.enable", Kind.TOGGLE),
            server("quarkus.log.file.path", Kind.TEXT),
            server("quarkus.log.category.\"com.tfyre\".level", Kind.TEXT));

    private static final Map<String, Setting> BY_KEY = new LinkedHashMap<>();

    static {
        APP.forEach(s -> BY_KEY.put(s.key(), s));
        SERVER.forEach(s -> BY_KEY.put(s.key(), s));
    }

    private SettingsCatalog() {
    }

    /** The option behind a full {@code .env} key, wherever it lives. */
    public static Optional<Setting> find(final String key) {
        final Setting direct = BY_KEY.get(key);
        if (direct != null) {
            return Optional.of(direct);
        }
        return entryOption(key, PRINTERS, PRINTER).or(() -> entryOption(key, USERS, USER));
    }

    private static Optional<Setting> entryOption(final String key, final String prefix, final List<Setting> options) {
        return entryId(key, prefix).flatMap(id -> {
            final String option = key.substring((prefix + id + ".").length());
            return options.stream().filter(s -> s.key().equals(option)).findFirst();
        });
    }

    /** {@code p1} from {@code bambu.printers.p1.ip}, as written - a name with a dot in it is quoted, and stays so. */
    public static Optional<String> entryId(final String key, final String prefix) {
        if (!key.startsWith(prefix)) {
            return Optional.empty();
        }
        final String rest = key.substring(prefix.length());
        final int from = rest.startsWith("\"") ? rest.indexOf('"', 1) + 1 : 0;
        final int dot = rest.indexOf('.', from);
        return dot <= 0 ? Optional.empty() : Optional.of(rest.substring(0, dot));
    }

    /** The printers or users in the file, in file order. */
    public static List<String> ids(final EnvFile file, final String prefix) {
        return file.entries().keySet().stream().flatMap(k -> entryId(k, prefix).stream()).distinct().toList();
    }

    public static boolean isPreheat(final String key) {
        return key.startsWith(PREHEAT + "[");
    }

    /** Whether a value must never be shown: its name says so, or it carries a login inside a web address. */
    public static boolean isSecret(final String key, final String value) {
        return find(key).map(Setting::secret).orElseGet(() -> SECRET.matcher(key).find())
                || value != null && value.matches("(?s).*://[^/\\s@]*:[^/\\s@]*@.*");
    }

    private static Setting server(final String key, final Kind kind) {
        return setting(key, kind, null, false);
    }

    private static Setting setting(final String key, final Kind kind, final String defaultValue, final boolean required) {
        final SettingsText.Text text = SettingsText.of(key);
        return new Setting(key, kind, defaultValue, required, CHOICES.getOrDefault(key, List.of()), groupOf(key),
                text.label(), text.help());
    }

    private static List<Setting> walk(final Class<?> type, final String prefix) {
        final List<Setting> result = new ArrayList<>();
        for (final Method m : type.getMethods()) {
            if (m.isDefault() || m.getParameterCount() > 0 || m.getDeclaringClass() == Object.class) {
                continue;
            }
            final WithName name = m.getAnnotation(WithName.class);
            final String key = prefix + (name == null ? kebab(m.getName()) : name.value());
            final boolean optional = m.getReturnType() == Optional.class;
            final Type value = optional ? ((ParameterizedType) m.getGenericReturnType()).getActualTypeArguments()[0]
                    : m.getGenericReturnType();
            if (!(value instanceof Class<?> c)) {
                continue; // printers, users, preheat
            }
            if (c.getEnclosingClass() == null && c != PrinterModel.class && c.isInterface()
                    || BambuConfig.class.getName().equals(outermost(c).getName())) {
                result.addAll(walk(c, key + "."));
                continue;
            }
            final WithDefault def = m.getAnnotation(WithDefault.class);
            result.add(setting(key, kindOf(key, c), def == null ? null : def.value(), !optional && def == null));
        }
        return result;
    }

    private static Class<?> outermost(final Class<?> c) {
        return c.getEnclosingClass() == null ? c : outermost(c.getEnclosingClass());
    }

    private static Kind kindOf(final String key, final Class<?> c) {
        if (CHOICES.containsKey(key)) {
            return Kind.CHOICE;
        }
        if (key.equals(FarmTimeZone.KEY)) {
            return Kind.TIME_ZONE;
        }
        if (c == boolean.class || c == Boolean.class) {
            return Kind.TOGGLE;
        }
        if (c == int.class || c == Integer.class || c == long.class || c == Long.class) {
            return Kind.WHOLE_NUMBER;
        }
        if (c == double.class || c == Double.class) {
            return Kind.NUMBER;
        }
        if (c == Duration.class) {
            return Kind.DURATION;
        }
        return SECRET.matcher(key).find() ? Kind.SECRET : Kind.TEXT;
    }

    static String kebab(final String method) {
        return method.replaceAll("([A-Z])", "-$1").toLowerCase();
    }

    private static List<Setting> ordered(final List<Setting> found, final String scope) {
        // Class.getMethods() has no order of its own: the text table's order, then anything it doesn't know
        return found.stream()
                .map(s -> scope.isEmpty() ? s : withText(s, SettingsText.of(scope + s.key())))
                .sorted(Comparator.<Setting>comparingInt(s -> SettingsText.position(scope + s.key())).thenComparing(Setting::key))
                .toList();
    }

    private static Setting withText(final Setting s, final SettingsText.Text text) {
        return new Setting(s.key(), s.kind(), s.defaultValue(), s.required(), s.choices(), s.group(), text.label(), text.help());
    }

    private static Group groupOf(final String key) {
        if (key.endsWith("-file") && key.startsWith("bambu.") || key.startsWith("bambu.backup.") || key.equals("bambu.batch-print.library")) {
            return Group.FILES;
        }
        if (key.startsWith("quarkus.")) {
            return Group.SERVER;
        }
        if (key.startsWith("bambu.ollama.") || key.startsWith("bambu.bed-diff.")) {
            return Group.AI;
        }
        if (key.startsWith("bambu.notifications.") || key.equals("bambu.digest-cron")) {
            return Group.ALERTS;
        }
        if (key.startsWith("bambu.etsy.")) {
            return Group.ETSY;
        }
        if (key.startsWith("bambu.ebay.")) {
            return Group.EBAY;
        }
        if (key.startsWith("bambu.cloud.")) {
            return Group.CLOUD;
        }
        if (key.startsWith("bambu.mcp.") || key.startsWith("bambu.desktop.")) {
            return Group.AGENTS;
        }
        if (key.startsWith("bambu.batch-print.") || key.equals("bambu.auto-start-settle")) {
            return Group.PRINTING;
        }
        if (key.contains("mediamtx") || key.contains("remote-view") || key.contains("live-view") || key.equals("bambu.ffmpeg-path")) {
            return Group.CAMERAS;
        }
        return Group.GENERAL;
    }
}
