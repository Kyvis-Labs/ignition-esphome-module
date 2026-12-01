import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Verifies an Ignition module signed by Inductive Automation's module-signer.
 *
 * <p>Checks that the module carries {@code certificates.p7b} containing the certificate with the
 * expected SHA-256 fingerprint, that the certificate is currently valid, and that every file entry
 * (other than the two signing entries) has a valid SHA256withRSA signature in
 * {@code signatures.properties}, with no missing, extra or duplicate entries.
 *
 * <p>Usage: {@code VerifyModuleSignature <module.modl> <expected-cert-sha256>}
 *
 * <p>Exit codes: 0 verified, 1 verification failed, 2 usage or I/O error.
 */
public final class VerifyModuleSignature {

    private static final String SIGNATURES = "signatures.properties";
    private static final String CHAIN = "certificates.p7b";

    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("usage: VerifyModuleSignature <module.modl> <expected-cert-sha256>");
            System.exit(2);
        }
        try {
            List<String> problems = verify(args[0], normalizeFingerprint(args[1]));
            if (!problems.isEmpty()) {
                System.err.println("FAILED: " + args[0]);
                problems.forEach(p -> System.err.println("  - " + p));
                System.exit(1);
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("ERROR: " + e);
            System.exit(2);
        }
    }

    static List<String> verify(String modulePath, String expectedFingerprint) throws IOException {
        List<String> problems = new ArrayList<>();

        try (ZipFile zip = new ZipFile(modulePath)) {
            List<ZipEntry> files = new ArrayList<>();
            Set<String> names = new HashSet<>();
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                if (!names.add(entry.getName())) {
                    problems.add("duplicate zip entry: " + entry.getName());
                }
                if (!entry.isDirectory()) {
                    files.add(entry);
                }
            }

            ZipEntry sigEntry = zip.getEntry(SIGNATURES);
            ZipEntry chainEntry = zip.getEntry(CHAIN);
            if (sigEntry == null || chainEntry == null) {
                problems.add("module is not signed (missing " + SIGNATURES + " or " + CHAIN + ")");
                return problems;
            }

            X509Certificate cert = findCertificate(zip, chainEntry, expectedFingerprint, problems);
            if (cert == null) {
                return problems;
            }
            try {
                cert.checkValidity();
            } catch (Exception e) {
                problems.add("certificate is not currently valid: " + e.getMessage());
            }

            Properties signatures = new Properties();
            // module-signer stores the properties through a Writer, then encodes with the JVM
            // default charset (UTF-8 in the tools image), so read them back as UTF-8.
            try (InputStream in = zip.getInputStream(sigEntry)) {
                signatures.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            }

            Set<String> expectedKeys = new HashSet<>();
            int verified = 0;
            for (ZipEntry entry : files) {
                String name = entry.getName();
                if (name.equals(SIGNATURES) || name.equals(CHAIN)) {
                    continue;
                }
                String key = "/" + name;
                expectedKeys.add(key);
                String b64 = signatures.getProperty(key);
                if (b64 == null) {
                    problems.add("no signature for entry: " + name);
                    continue;
                }
                byte[] content;
                try (InputStream in = zip.getInputStream(entry)) {
                    content = in.readAllBytes();
                }
                if (verifySignature(cert, content, b64)) {
                    verified++;
                } else {
                    problems.add("bad signature for entry: " + name);
                }
            }

            for (String key : signatures.stringPropertyNames()) {
                if (!expectedKeys.contains(key)) {
                    problems.add("signature for an entry that is not in the module: " + key);
                }
            }

            if (problems.isEmpty()) {
                System.out.println("OK: " + modulePath);
                System.out.println("  entries verified: " + verified);
                System.out.println("  signer:           " + cert.getSubjectX500Principal().getName());
                System.out.println("  cert sha256:      " + formatFingerprint(expectedFingerprint));
                System.out.println("  cert expires:     " + cert.getNotAfter().toInstant());
            }
        }
        return problems;
    }

    private static X509Certificate findCertificate(ZipFile zip, ZipEntry chainEntry,
                                                   String expectedFingerprint, List<String> problems)
            throws IOException {
        byte[] chainBytes;
        try (InputStream in = zip.getInputStream(chainEntry)) {
            chainBytes = in.readAllBytes();
        }
        Collection<? extends Certificate> certs;
        try {
            certs = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(chainBytes));
        } catch (Exception e) {
            problems.add("cannot parse " + CHAIN + ": " + e.getMessage());
            return null;
        }
        List<String> seen = new ArrayList<>();
        for (Certificate c : certs) {
            String fp = sha256Hex(encoded(c));
            seen.add(formatFingerprint(fp));
            if (fp.equals(expectedFingerprint) && c instanceof X509Certificate) {
                return (X509Certificate) c;
            }
        }
        problems.add("no certificate with the expected fingerprint " + formatFingerprint(expectedFingerprint)
                + " in " + CHAIN + " (found: " + (seen.isEmpty() ? "none" : String.join(", ", seen)) + ")");
        return null;
    }

    private static boolean verifySignature(X509Certificate cert, byte[] content, String b64) {
        try {
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(cert.getPublicKey());
            sig.update(content);
            return sig.verify(Base64.getDecoder().decode(b64.trim()));
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] encoded(Certificate c) {
        try {
            return c.getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String normalizeFingerprint(String fp) {
        String hex = fp.replaceAll("(?i)^sha-?256\\s*(fingerprint)?\\s*[=:]?\\s*", "")
                .replaceAll("[:\\s]", "")
                .toLowerCase(Locale.ROOT);
        if (!hex.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("expected a SHA-256 fingerprint (64 hex digits), got: " + fp);
        }
        return hex;
    }

    private static String formatFingerprint(String hex) {
        return hex.toUpperCase(Locale.ROOT).replaceAll("(..)(?!$)", "$1:");
    }
}
