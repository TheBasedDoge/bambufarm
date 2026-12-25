package com.tfyre.bambu.certificate;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** What a browser would make of a certificate. */
public final class CertificateFacts {

    private static final int DNS_NAME = 2;
    private static final int IP_ADDRESS = 7;
    private static final String SERVER_USE = "1.3.6.1.5.5.7.3.1";
    private static final String ANY_USE = "2.5.29.37.0";
    private static final int RSA_MIN_BITS = 2048;

    private CertificateFacts() {
    }

    /** Whole days until it ends; negative once it has. */
    public static long daysLeft(final X509Certificate c, final Instant now) {
        return Math.floorDiv(Duration.between(now, c.getNotAfter().toInstant()).toSeconds(), Duration.ofDays(1).toSeconds());
    }

    /** The names and addresses it is for. Not the subject: browsers stopped looking at that. */
    public static List<String> names(final X509Certificate c) {
        try {
            final Collection<List<?>> all = c.getSubjectAlternativeNames();
            return all == null ? List.of() : all.stream()
                    .filter(n -> n.get(0).equals(DNS_NAME) || n.get(0).equals(IP_ADDRESS))
                    .map(n -> String.valueOf(n.get(1))).toList();
        } catch (CertificateParsingException ex) {
            return List.of();
        }
    }

    public static boolean covers(final X509Certificate c, final String host) {
        final String h = host.toLowerCase(Locale.ROOT);
        final int dot = h.indexOf('.');
        final boolean address = h.matches("[0-9.]+") || h.contains(":");
        return names(c).stream().map(n -> n.toLowerCase(Locale.ROOT))
                .anyMatch(n -> n.equals(h) || !address && dot > 0 && n.startsWith("*.") && n.substring(1).equals(h.substring(dot)));
    }

    /** "Let's Encrypt R12", or "itself" for a self-made one. */
    public static String issuer(final X509Certificate c) {
        if (CertificateBundle.selfSigned(c)) {
            return "itself (self-made)";
        }
        final String dn = c.getIssuerX500Principal().getName();
        final Optional<String> org = part(dn, "O");
        final Optional<String> name = part(dn, "CN");
        return org.isPresent() && name.isPresent() && !name.get().contains(org.get()) ? org.get() + " " + name.get()
                : name.or(() -> org).orElse(dn);
    }

    private static Optional<String> part(final String dn, final String type) {
        try {
            return new LdapName(dn).getRdns().stream().filter(r -> r.getType().equalsIgnoreCase(type))
                    .map(Rdn::getValue).map(String::valueOf).findFirst();
        } catch (InvalidNameException ex) {
            return Optional.empty();
        }
    }

    /** SHA-256, the way browsers show it. */
    public static String fingerprint(final X509Certificate c) {
        try {
            return HexFormat.ofDelimiter(":").withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(c.getEncoded()));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The certificate authorities Java knows, which are about the ones browsers know. */
    public static X509TrustManager knownAuthorities() {
        try {
            final TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            f.init((KeyStore) null);
            return Arrays.stream(f.getTrustManagers()).filter(X509TrustManager.class::isInstance).map(X509TrustManager.class::cast)
                    .findFirst().orElseThrow();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static boolean trusted(final List<X509Certificate> chain, final X509TrustManager authorities) {
        try {
            authorities.checkServerTrusted(chain.toArray(X509Certificate[]::new), "UNKNOWN");
            return true;
        } catch (CertificateException ex) {
            return false;
        }
    }

    /** Why the web server or every browser would refuse it. Such a certificate can't be put in place. */
    static List<String> faults(final X509Certificate c, final Instant now) {
        final List<String> out = new ArrayList<>();
        if (now.isAfter(c.getNotAfter().toInstant())) {
            out.add("This certificate has already expired.");
        }
        if (now.isBefore(c.getNotBefore().toInstant())) {
            out.add("This certificate isn't valid yet.");
        }
        if (c.getPublicKey() instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() < RSA_MIN_BITS) {
            out.add("Its key is too short for today's browsers.");
        }
        try {
            final List<String> uses = c.getExtendedKeyUsage();
            if (uses != null && !uses.contains(SERVER_USE) && !uses.contains(ANY_USE)) {
                out.add("This certificate isn't meant for a web server.");
            }
        } catch (CertificateParsingException ex) {
            out.add("This certificate is damaged.");
        }
        return out;
    }

    /**
     * What works but is probably not what was meant.
     *
     * @param hosts   the addresses the farm is opened at
     * @param current the certificate in use, if it could be read
     */
    static List<String> doubts(final List<X509Certificate> chain, final Collection<String> hosts,
            final Optional<X509Certificate> current, final X509TrustManager authorities, final Instant now) {
        final List<String> out = new ArrayList<>();
        final X509Certificate c = chain.getFirst();
        hosts.stream().distinct().filter(h -> !covers(c, h)).forEach(h -> out.add(
                "It isn't for %s, so browsers will warn there%s.".formatted(h,
                        current.filter(old -> covers(old, h)).isPresent() ? ". The one in use now is" : "")));
        if (faults(c, now).isEmpty() && !trusted(chain, authorities)) {
            out.add(CertificateBundle.selfSigned(c) ? "It is self-made, so every browser will warn once."
                    : chain.size() == 1 ? "Browsers may not trust it: the intermediate certificate is probably missing. "
                    + "Use the file your provider calls the full chain."
                    : "Browsers may not trust it: it doesn't lead to a certificate authority the app knows.");
        }
        if (current.filter(old -> old.getNotAfter().after(c.getNotAfter())).isPresent()) {
            out.add("It ends before the one in use now.");
        }
        return out;
    }
}
