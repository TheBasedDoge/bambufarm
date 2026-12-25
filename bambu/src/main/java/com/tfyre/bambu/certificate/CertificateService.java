package com.tfyre.bambu.certificate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.certificate.CertificateBundle.UnusableException;
import com.tfyre.bambu.printer.BedWaitingService;
import com.tfyre.bambu.printer.NotificationService;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The HTTPS certificate of the farm's web server: what it is, a warning before it ends, and putting in a new one.
 * <p>
 * The app has no say over the web server's container. It only writes one file into a folder the two share
 * ({@code data/https}, read-only for the web server), and {@code nginx-certificate.sh} in that container tests the
 * file and loads it. Whether that worked is then read from the web server itself, over a normal HTTPS connection.
 * If the new certificate isn't being served after {@link #LOAD_TIME}, the old file goes back.
 */
@ApplicationScoped
public class CertificateService {

    public enum Place {
        /** The web server in front of the app has it. */
        WEB_SERVER,
        /** The app serves HTTPS itself, with files named in its settings. */
        APP,
        /** Nothing here uses a certificate. */
        NONE,
        /** There should be one, but it can't be read. */
        UNREADABLE
    }

    /** {@code problem} is only set when it can't be read; {@code chain} is empty then, and for {@link Place#NONE}. */
    public record Status(Place place, List<X509Certificate> chain, String problem) {

        public Optional<X509Certificate> certificate() {
            return chain.stream().findFirst();
        }
    }

    /** Certificates that can be put back: the one before, or the web server's own files when {@code certificate} is empty. */
    public record Earlier(Optional<X509Certificate> certificate) {
    }

    record Told(String fingerprint, int level) {
    }

    private static final String ACTIVE = "certificate.pem";
    private static final String PREVIOUS = "previous.pem";
    /** The file to go back to while a change is being tried. */
    private static final String UNDO = "undo.pem";
    private static final String TOLD_FILE = "bambu-certificate.json";
    private static final Duration CONNECT_TIME = Duration.ofSeconds(4);
    /** The web server looks for a new file every two seconds. */
    static final Duration LOAD_TIME = Duration.ofSeconds(25);

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    NotificationService notifications;
    @Inject
    BedWaitingService bedWaiting;

    Duration loadTime = LOAD_TIME;

    /** Read on first use: it is a few hundred certificates. */
    private static final class Known {

        private static final X509TrustManager AUTHORITIES = CertificateFacts.knownAuthorities();
    }

    private Path dataDir() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent();
    }

    Path folder() {
        return dataDir().resolve("https");
    }

    /** Whether the web server watches for a certificate from here. Setting that up creates the folder. */
    public boolean canReplace() {
        return Files.isDirectory(folder());
    }

    public int warnDays() {
        return config.notifications().certificateDays();
    }

    /** Whether browsers accept it without a warning, as far as can be told from here. */
    public boolean trusted(final List<X509Certificate> chain) {
        return CertificateFacts.trusted(chain, Known.AUTHORITIES);
    }

    // ---- What is there ----

    public Status status() {
        final String watched = config.mcp().tlsCheck();
        final boolean own = set("quarkus.http.ssl.certificate.files") || set("quarkus.http.ssl.certificate.key-store-file");
        // The Windows program is opened over plain http and has no web server in front
        if (!own && Boolean.getBoolean("bambufarm.launcher")) {
            return new Status(Place.NONE, List.of(), null);
        }
        try {
            return new Status(Place.WEB_SERVER, served(watched), null);
        } catch (UnknownHostException ex) {
            if (!own) {
                return new Status(Place.NONE, List.of(), null);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException ex) {
            if (!own) {
                return new Status(Place.UNREADABLE, List.of(), "%s doesn't answer: %s".formatted(watched, ex.getMessage()));
            }
        }
        final String self = "127.0.0.1:" + ConfigProvider.getConfig().getOptionalValue("quarkus.http.ssl-port", Integer.class).orElse(8443);
        try {
            return new Status(Place.APP, served(self), null);
        } catch (IOException | GeneralSecurityException | RuntimeException ex) {
            return new Status(Place.UNREADABLE, List.of(), "The app's own HTTPS port doesn't answer: " + ex.getMessage());
        }
    }

    private static boolean set(final String key) {
        return ConfigProvider.getConfig().getOptionalValue(key, String.class).filter(v -> !v.isBlank()).isPresent();
    }

    /** The host name people open the farm at, as far as the settings say. */
    public Optional<String> publicHost() {
        return config.notifications().baseUrl().filter(u -> !u.isBlank()).map(u -> URI.create(u.strip()).getHost())
                .filter(h -> h != null && !h.isBlank());
    }

    /** Where {@link #status()} looks, for the health check. */
    public String watched() {
        final String host = config.mcp().tlsCheck();
        return publicHost().map(h -> host + " as " + h).orElse(host);
    }

    /** The certificates a server shows. Nothing is sent over the connection, so it doesn't matter whether they can be trusted. */
    private List<X509Certificate> served(final String target) throws IOException, GeneralSecurityException {
        final int colon = target.lastIndexOf(':');
        final String host = colon > 0 ? target.substring(0, colon) : target;
        final InetSocketAddress address = new InetSocketAddress(host, colon > 0 ? Integer.parseInt(target.substring(colon + 1)) : 443);
        if (address.isUnresolved()) {
            throw new UnknownHostException(host);
        }
        // A new one each time: a resumed session would show the certificate from before
        final SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[] { new LookOnly() }, null);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(address, (int) CONNECT_TIME.toMillis());
            s.setSoTimeout((int) CONNECT_TIME.toMillis());
            final String name = publicHost().orElse(host);
            if (!name.matches("[0-9.]+") && !name.contains(":")) {
                final SSLParameters params = s.getSSLParameters();
                params.setServerNames(List.of(new SNIHostName(name)));
                s.setSSLParameters(params);
            }
            s.startHandshake();
            return Arrays.stream(s.getSession().getPeerCertificates()).map(X509Certificate.class::cast).toList();
        }
    }

    // ---- Putting in another one ----

    /** Reasons not to use it at all. */
    public List<String> faults(final CertificateBundle bundle) {
        return CertificateFacts.faults(bundle.certificate(), Instant.now());
    }

    /** Reasons to think twice. {@code openedAt} is the address in the browser right now. */
    public List<String> doubts(final CertificateBundle bundle, final Collection<String> openedAt, final Optional<X509Certificate> current) {
        final List<String> hosts = new java.util.ArrayList<>(openedAt);
        publicHost().ifPresent(hosts::add);
        return CertificateFacts.doubts(bundle.chain(), hosts, current, Known.AUTHORITIES, Instant.now());
    }

    /** Returns once the web server shows it. Otherwise everything is as before, and the exception says why. */
    public synchronized void replace(final CertificateBundle bundle, final String by) throws UnusableException, IOException {
        final List<String> faults = faults(bundle);
        if (!faults.isEmpty()) {
            throw new UnusableException(String.join(" ", faults));
        }
        swap(bundle.toPem(), chain -> chain.equals(bundle.chain()));
        Log.infof("Certificate: %s put in a new one from %s, valid until %s", by, CertificateFacts.issuer(bundle.certificate()),
                bundle.certificate().getNotAfter().toInstant());
    }

    /** What {@link #goBack} would bring back; empty when nothing was ever replaced here. */
    public Optional<Earlier> earlier() {
        if (Files.isRegularFile(folder().resolve(PREVIOUS))) {
            try {
                return Optional.of(new Earlier(Optional.of(read(PREVIOUS).certificate())));
            } catch (IOException | UnusableException ex) {
                Log.warnf("Certificate: %s can't be read: %s", PREVIOUS, ex.getMessage());
                return Optional.empty();
            }
        }
        return Files.isRegularFile(folder().resolve(ACTIVE)) ? Optional.of(new Earlier(Optional.empty())) : Optional.empty();
    }

    /** Swaps the certificate in use with the one before it, so doing it twice changes nothing. */
    public synchronized void goBack(final String by) throws UnusableException, IOException {
        final Earlier to = earlier().orElseThrow(() -> new UnusableException("There is no earlier certificate here."));
        if (to.certificate().isPresent()) {
            final CertificateBundle bundle = read(PREVIOUS);
            swap(bundle.toPem(), chain -> chain.equals(bundle.chain()));
        } else {
            final List<X509Certificate> now = read(ACTIVE).chain();
            swap(null, chain -> !chain.equals(now));
        }
        Log.infof("Certificate: %s went back to the earlier one", by);
    }

    private CertificateBundle read(final String name) throws IOException, UnusableException {
        return CertificateBundle.read(Map.of(name, Files.readAllBytes(folder().resolve(name))));
    }

    /**
     * @param next   the new file, or null for the web server's own certificate
     * @param loaded whether the certificates being served are the wanted ones
     */
    private void swap(final byte[] next, final Predicate<List<X509Certificate>> loaded) throws UnusableException, IOException {
        if (!canReplace()) {
            throw new UnusableException("The web server isn't set up to take a certificate from the app.");
        }
        final Path active = folder().resolve(ACTIVE);
        final Path undo = folder().resolve(UNDO);
        Files.deleteIfExists(undo);
        if (Files.exists(active)) {
            // With its time: the web server prefers its own file when that is newer
            Files.copy(active, undo, StandardCopyOption.COPY_ATTRIBUTES);
        }
        try {
            if (next == null) {
                Files.delete(active);
            } else {
                write(active, next);
            }
            waitUntil(loaded);
        } catch (UnusableException | IOException | RuntimeException ex) {
            if (Files.exists(undo)) {
                move(undo, active);
            } else {
                Files.deleteIfExists(active);
            }
            Log.warnf("Certificate: the change was undone: %s", ex.getMessage());
            throw ex;
        }
        if (Files.exists(undo)) {
            move(undo, folder().resolve(PREVIOUS));
        } else {
            Files.deleteIfExists(folder().resolve(PREVIOUS));
        }
    }

    private void waitUntil(final Predicate<List<X509Certificate>> loaded) throws UnusableException {
        final Instant end = Instant.now().plus(loadTime);
        do {
            try {
                Thread.sleep(500);
                if (loaded.test(served(config.mcp().tlsCheck()))) {
                    return;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (IOException | GeneralSecurityException ex) {
                Log.debugf("Certificate: the web server doesn't answer yet: %s", ex.getMessage());
            }
        } while (Instant.now().isBefore(end));
        throw new UnusableException("The web server didn't start using it, so the certificate from before is back. "
                + "The web server's own log says why: docker compose logs nginx");
    }

    /** Readable by this user only, and complete before it gets its name. */
    private static void write(final Path target, final byte[] content) throws IOException {
        final Path fresh = target.resolveSibling(target.getFileName() + ".new");
        Files.deleteIfExists(fresh);
        Files.createFile(fresh);
        try {
            if (Files.getFileStore(fresh).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(fresh, PosixFilePermissions.fromString("rw-------"));
            }
            Files.write(fresh, content);
            Files.setLastModifiedTime(fresh, FileTime.from(Instant.now()));
            move(fresh, target);
        } finally {
            Files.deleteIfExists(fresh);
        }
    }

    private static void move(final Path from, final Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    // ---- The warning ----

    /** 0 while there is time, then one higher at each point worth another alert, up to 5 once it has ended. */
    static int level(final long daysLeft, final int warnDays) {
        if (warnDays <= 0 || daysLeft >= warnDays) {
            return 0;
        }
        return daysLeft < 0 ? 5 : daysLeft < 1 ? 4 : daysLeft < 3 ? 3 : daysLeft < 7 ? 2 : 1;
    }

    /** "has EXPIRED" or "expires in 5 days", when it's time to say so. */
    public Optional<String> warning() {
        return status().certificate().flatMap(this::warning);
    }

    private Optional<String> warning(final X509Certificate c) {
        final long days = CertificateFacts.daysLeft(c, Instant.now());
        return level(days, warnDays()) == 0 ? Optional.empty() : Optional.of("the HTTPS certificate " + (days < 0 ? "has EXPIRED"
                : days == 0 ? "expires within a day" : "expires in %d day%s".formatted(days, days == 1 ? "" : "s")));
    }

    @Scheduled(every = "1h", delayed = "3m", identity = "certificate-check", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void check() {
        if (warnDays() <= 0 || bedWaiting.quietNow()) {
            return;
        }
        status().certificate().ifPresent(c -> {
            final int level = level(CertificateFacts.daysLeft(c, Instant.now()), warnDays());
            final Told now = new Told(CertificateFacts.fingerprint(c), level);
            final Told before = told();
            if (level == 0 || now.fingerprint().equals(before.fingerprint()) && level <= before.level()) {
                return;
            }
            final String text = warning(c).orElseThrow();
            notifications.notifyEvent("certificate", "farm", "%s (%s). %s".formatted(
                    Character.toUpperCase(text.charAt(0)) + text.substring(1), String.join(", ", CertificateFacts.names(c)),
                    "After that, browsers warn before they open the farm's page. "
                    + "Put in a new one under Settings > Certificate."));
            try {
                mapper.writeValue(dataDir().resolve(TOLD_FILE).toFile(), now);
            } catch (IOException ex) {
                Log.errorf("Certificate: could not write %s: %s", TOLD_FILE, ex.getMessage());
            }
        });
    }

    private Told told() {
        final Path file = dataDir().resolve(TOLD_FILE);
        try {
            return Files.exists(file) ? mapper.readValue(file.toFile(), Told.class) : new Told("", 0);
        } catch (IOException ex) {
            return new Told("", 0);
        }
    }

    /** Accepts any certificate, because the connection is only used to look at it. */
    private static final class LookOnly implements X509TrustManager {

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
