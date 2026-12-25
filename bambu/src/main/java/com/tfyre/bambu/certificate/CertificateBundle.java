package com.tfyre.bambu.certificate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.pkcs.RSAPrivateKey;
import org.bouncycastle.asn1.sec.ECPrivateKey;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;

/**
 * A certificate, the certificates that vouch for it in the order a web server sends them, and its private key.
 * {@link #toString()} leaves the key out, so it can't end up in a log.
 */
public record CertificateBundle(List<X509Certificate> chain, PrivateKey key) {

    /** What's wrong with the files, for the person who picked them. Never holds any of their content. */
    public static class UnusableException extends Exception {

        public UnusableException(final String message) {
            super(message);
        }
    }

    private static final Pattern PEM = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    private static final String HAS_PASSWORD = "%s: this key is protected by a password. Save it without one first: "
            + "openssl pkey -in old.key -out new.key";

    public X509Certificate certificate() {
        return chain.getFirst();
    }

    /**
     * Finds the certificate and its key in any number of files, whichever file holds what and in any order.
     *
     * @param files name and content
     */
    public static CertificateBundle read(final Map<String, byte[]> files) throws UnusableException {
        final List<X509Certificate> certificates = new ArrayList<>();
        final List<PrivateKey> keys = new ArrayList<>();
        for (final Map.Entry<String, byte[]> file : files.entrySet()) {
            readFile(file.getKey(), file.getValue(), certificates, keys);
        }
        if (certificates.isEmpty()) {
            throw new UnusableException("The certificate is still missing. Add its file too.");
        }
        if (keys.isEmpty()) {
            throw new UnusableException("The private key is still missing. Add its file too.");
        }
        for (final PrivateKey key : keys) {
            // A renewed certificate can keep its key, so an old copy among the files fits as well
            final Optional<X509Certificate> own = certificates.stream().filter(c -> fits(key, c.getPublicKey()))
                    .max(Comparator.comparing(X509Certificate::getNotAfter));
            if (own.isPresent()) {
                return new CertificateBundle(chainOf(own.get(), certificates), key);
            }
        }
        throw new UnusableException("The private key belongs to a different certificate.");
    }

    private static void readFile(final String name, final byte[] content, final List<X509Certificate> certificates,
            final List<PrivateKey> keys) throws UnusableException {
        final String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pfx") || lower.endsWith(".p12")) {
            throw new UnusableException(name + ": save it in PEM format first: openssl pkcs12 -in file.pfx -out farm.pem -nodes");
        }
        final Matcher m = PEM.matcher(new String(content, StandardCharsets.ISO_8859_1));
        boolean found = false;
        while (m.find()) {
            final String type = m.group(1);
            if (type.equals("ENCRYPTED PRIVATE KEY") || m.group(2).contains("ENCRYPTED")) {
                throw new UnusableException(HAS_PASSWORD.formatted(name));
            }
            final boolean certificate = type.equals("CERTIFICATE");
            if (!certificate && !type.endsWith("PRIVATE KEY")) {
                continue; // EC PARAMETERS, a signing request
            }
            found = true;
            try {
                final byte[] der = Base64.getMimeDecoder().decode(m.group(2));
                if (certificate) {
                    certificates.add(parse(der));
                } else {
                    keys.add(key(type, der));
                }
            } catch (GeneralSecurityException | IOException | RuntimeException ex) {
                // Without the cause: its message can quote what it was reading
                throw new UnusableException("%s: the %s in it is damaged or of a kind the web server can't use."
                        .formatted(name, certificate ? "certificate" : "private key"));
            }
        }
        if (!found) {
            try {
                certificates.add(parse(content));
            } catch (CertificateException ex) {
                throw new UnusableException(name + ": there is no certificate or private key in this file.");
            }
        }
    }

    private static X509Certificate parse(final byte[] der) throws CertificateException {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
    }

    /** Java reads only the newer PKCS#8 form; Let's Encrypt clients and OpenSSL also write the two older ones. */
    private static PrivateKey key(final String type, final byte[] der) throws GeneralSecurityException, IOException {
        final PrivateKeyInfo info = switch (type) {
            case "RSA PRIVATE KEY" -> new PrivateKeyInfo(
                    new AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption, DERNull.INSTANCE), RSAPrivateKey.getInstance(der));
            case "EC PRIVATE KEY" -> {
                final ECPrivateKey ec = ECPrivateKey.getInstance(der);
                yield new PrivateKeyInfo(new AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, ec.getParametersObject()), ec);
            }
            default -> PrivateKeyInfo.getInstance(der);
        };
        final boolean rsa = PKCSObjectIdentifiers.rsaEncryption.equals(info.getPrivateKeyAlgorithm().getAlgorithm());
        return KeyFactory.getInstance(rsa ? "RSA" : "EC").generatePrivate(new PKCS8EncodedKeySpec(info.getEncoded()));
    }

    /** Whether something signed with the key checks out with the certificate. */
    private static boolean fits(final PrivateKey key, final PublicKey certificate) {
        if (!key.getAlgorithm().equals(certificate.getAlgorithm())) {
            return false;
        }
        try {
            final byte[] sample = "BambuFarm".getBytes(StandardCharsets.US_ASCII);
            final Signature s = Signature.getInstance(key.getAlgorithm().equals("RSA") ? "SHA256withRSA" : "SHA256withECDSA");
            s.initSign(key);
            s.update(sample);
            final byte[] signed = s.sign();
            s.initVerify(certificate);
            s.update(sample);
            return s.verify(signed);
        } catch (GeneralSecurityException ex) {
            return false;
        }
    }

    /** The certificate first, then who signed it, and so on. The root is left out: browsers use their own copy. */
    private static List<X509Certificate> chainOf(final X509Certificate own, final Collection<X509Certificate> all) {
        final List<X509Certificate> chain = new ArrayList<>(List.of(own));
        X509Certificate last = own;
        while (!selfSigned(last)) {
            final X509Certificate child = last;
            final Optional<X509Certificate> issuer = all.stream().filter(c -> !chain.contains(c) && signed(c, child))
                    .max(Comparator.comparing(X509Certificate::getNotAfter));
            if (issuer.isEmpty() || selfSigned(issuer.get())) {
                break;
            }
            last = issuer.get();
            chain.add(last);
        }
        return List.copyOf(chain);
    }

    static boolean selfSigned(final X509Certificate c) {
        return signed(c, c);
    }

    private static boolean signed(final X509Certificate issuer, final X509Certificate child) {
        if (!issuer.getSubjectX500Principal().equals(child.getIssuerX500Principal())) {
            return false;
        }
        try {
            child.verify(issuer.getPublicKey());
            return true;
        } catch (GeneralSecurityException ex) {
            return false;
        }
    }

    /** One file with everything, which is what nginx reads for both the certificate and the key. */
    byte[] toPem() {
        final StringBuilder out = new StringBuilder();
        try {
            for (final X509Certificate c : chain) {
                append(out, "CERTIFICATE", c.getEncoded());
            }
        } catch (CertificateException ex) {
            throw new IllegalStateException("a certificate that was read can't be written", ex);
        }
        append(out, "PRIVATE KEY", key.getEncoded());
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static void append(final StringBuilder out, final String type, final byte[] der) {
        out.append("-----BEGIN ").append(type).append("-----\n")
                .append(Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(der))
                .append("\n-----END ").append(type).append("-----\n");
    }

    @Override
    public String toString() {
        return "CertificateBundle[" + certificate().getSubjectX500Principal() + "]";
    }
}
