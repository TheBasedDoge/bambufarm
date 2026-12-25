package com.tfyre.bambu.certificate;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;

/** Certificates made up on the spot, so no key has to be kept with the code. */
final class TestCertificates {

    record Made(X509Certificate certificate, KeyPair keys) {
    }

    private static long serial = 1;

    private TestCertificates() {
    }

    static KeyPair keys(final String algorithm, final int bits) throws Exception {
        final KeyPairGenerator g = KeyPairGenerator.getInstance(algorithm);
        g.initialize(bits);
        return g.generateKeyPair();
    }

    /** Signed by an RSA {@code issuer}, or by itself when that is null. */
    static Made make(final String name, final Made issuer, final KeyPair keys, final int fromDays, final int toDays, final String... hosts)
            throws Exception {
        final AlgorithmIdentifier rsa = new AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption, DERNull.INSTANCE);
        final V3TBSCertificateGenerator g = new V3TBSCertificateGenerator();
        g.setSerialNumber(new org.bouncycastle.asn1.ASN1Integer(BigInteger.valueOf(serial++)));
        g.setSignature(rsa);
        g.setIssuer(new X500Name("CN=" + (issuer == null ? name : issuer.certificate().getSubjectX500Principal().getName().substring(3))));
        g.setSubject(new X500Name("CN=" + name));
        g.setStartDate(new Time(Date.from(Instant.now().plus(Duration.ofDays(fromDays)))));
        g.setEndDate(new Time(Date.from(Instant.now().plus(Duration.ofDays(toDays)).plusSeconds(600))));
        g.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(keys.getPublic().getEncoded()));
        final ExtensionsGenerator ext = new ExtensionsGenerator();
        ext.addExtension(Extension.basicConstraints, true, new BasicConstraints(hosts.length == 0));
        if (hosts.length > 0) {
            ext.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(Arrays.stream(hosts)
                    .map(h -> new GeneralName(h.matches("[0-9.]+") ? GeneralName.iPAddress : GeneralName.dNSName, h)).toArray(GeneralName[]::new)));
        }
        g.setExtensions(ext.generate());
        final TBSCertificate tbs = g.generateTBSCertificate();
        final Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign((issuer == null ? keys : issuer.keys()).getPrivate());
        s.update(tbs.getEncoded("DER"));
        final ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(tbs);
        v.add(rsa);
        v.add(new DERBitString(s.sign()));
        return new Made((X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(new DERSequence(v).getEncoded("DER"))), keys);
    }

    static byte[] pem(final String type, final byte[] der) {
        return "-----BEGIN %1$s-----\n%2$s\n-----END %1$s-----\n".formatted(type, Base64.getMimeEncoder().encodeToString(der))
                .getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] join(final byte[]... parts) {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        Arrays.stream(parts).forEach(out::writeBytes);
        return out.toByteArray();
    }

    static byte[] pem(final Made... all) throws Exception {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (final Made m : all) {
            out.writeBytes(pem("CERTIFICATE", m.certificate().getEncoded()));
        }
        return out.toByteArray();
    }
}
