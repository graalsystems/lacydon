package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link KdcKeys}: the vectors of RFC 3961 (n-fold) and RFC 3962 (AES string-to-key), the derivation of the image, the
 * keytab layout — and the proof that matters: {@code kinit -k -t} with the Java keytab against the REAL managed KDC
 * ({@code graal-rt-test/kdc:1.21.3}, skipped when Docker or the image is missing, like #342).
 */
public class KdcKeysTest {

    public static final String IMAGE = System.getProperty("graal.test.kdc.image", "graal-rt-test/kdc:1.21.3");
    private static final HexFormat HEX = HexFormat.of();

    @Test
    @DisplayName("n-fold : vecteurs de la RFC 3961")
    void nfoldVectors() {
        assertThat(HEX.formatHex(KdcKeys.nfold("012345".getBytes(StandardCharsets.US_ASCII), 8))).isEqualTo("be072631276b1955");
        assertThat(HEX.formatHex(KdcKeys.nfold("password".getBytes(StandardCharsets.US_ASCII), 7))).isEqualTo("78a07b6caf85fa");
        assertThat(HEX.formatHex(KdcKeys.nfold("Rough Consensus, and Running Code".getBytes(StandardCharsets.US_ASCII), 8)))
                .isEqualTo("bb6ed30870b7f0e0");
        assertThat(HEX.formatHex(KdcKeys.nfold("kerberos".getBytes(StandardCharsets.US_ASCII), 8))).isEqualTo("6b65726265726f73");
        assertThat(HEX.formatHex(KdcKeys.nfold("kerberos".getBytes(StandardCharsets.US_ASCII), 16)))
                .isEqualTo("6b65726265726f737b9b5b2b93132b93");
    }

    @Test
    @DisplayName("string-to-key AES : vecteurs de la RFC 3962 (annexe B)")
    void rfc3962Vectors() {
        String salt = "ATHENA.MIT.EDUraeburn";
        assertThat(HEX.formatHex(KdcKeys.pbkdf2HmacSha1("password".getBytes(StandardCharsets.UTF_8), salt.getBytes(StandardCharsets.UTF_8), 1, 16)))
                .isEqualTo("cdedb5281bb2f801565a1122b2563515");
        assertThat(HEX.formatHex(KdcKeys.stringToKey("password", salt, 16, 1))).isEqualTo("42263c6e89f4fc28b8df68ee09799f15");
        assertThat(HEX.formatHex(KdcKeys.stringToKey("password", salt, 32, 1)))
                .isEqualTo("fe697b52bc0d3ce14432ba036a92e65bbb52280990a2fa27883998d72af30161");
        assertThat(HEX.formatHex(KdcKeys.stringToKey("password", salt, 16, 2))).isEqualTo("c651bf29e2300ac27fa469d693bdda13");
        assertThat(HEX.formatHex(KdcKeys.stringToKey("password", salt, 32, 2)))
                .isEqualTo("a2e16d16b36069c135d5e9d2e25f896102685618b95914b467c67622225824ff");
        assertThat(HEX.formatHex(KdcKeys.stringToKey("password", salt, 16, 1200))).isEqualTo("4c01cd46d632d01e6dbe230a01ed642a");
        assertThat(HEX.formatHex(KdcKeys.stringToKey("password", salt, 32, 1200)))
                .isEqualTo("55a6ac740ad17b4846941051e1e8b0a7548d93b0ab30a8bc3ff16280382b8c2a");
    }

    @Test
    @DisplayName("dérivation : la même que graal-kdc.sh (HMAC-SHA256 de la clé racine, préfixe graal-kdc/v1|)")
    void derivation() throws Exception {
        String root = "00".repeat(31) + "01";
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(HEX.parseHex(root), "HmacSHA256"));
        String expected = HEX.formatHex(mac.doFinal("graal-kdc/v1|principal|run/p1@ACME.GRAAL|1".getBytes(StandardCharsets.UTF_8)));
        assertThat(KdcKeys.password(root, "ACME.GRAAL", "run/p1", 1)).isEqualTo(expected).hasSize(64).matches("[0-9a-f]+");
        assertThat(KdcKeys.password(root, "ACME.GRAAL", "run/p1", 2)).isNotEqualTo(expected);
        assertThat(KdcKeys.salt("ACME.GRAAL", "hive/hms.ns.svc")).isEqualTo("ACME.GRAALhivehms.ns.svc");
        assertThatThrownBy(() -> KdcKeys.secret("ABC", "x")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("ABC");
        assertThatThrownBy(() -> KdcKeys.password(root, "acme", "run/p1", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KdcKeys.password(root, "ACME", "a/b/c", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KdcKeys.password(root, "ACME", "run/p1", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("keytab : format 0x0502, deux entrées (aes256 puis aes128) au kvno du principal")
    void keytabLayout() {
        String root = randomRoot();
        byte[] keytab = KdcKeys.keytab(root, "ACME.GRAAL", "hive/hms.ns.svc", 3);
        ByteBuffer b = ByteBuffer.wrap(keytab);
        assertThat(b.getShort()).isEqualTo((short) 0x0502);
        List<Integer> enctypes = new ArrayList<>();
        while (b.hasRemaining()) {
            int size = b.getInt();
            int end = b.position() + size;
            assertThat(b.getShort()).isEqualTo((short) 2);
            assertThat(string(b)).isEqualTo("ACME.GRAAL");
            assertThat(string(b)).isEqualTo("hive");
            assertThat(string(b)).isEqualTo("hms.ns.svc");
            assertThat(b.getInt()).isEqualTo(1);
            b.getInt();
            assertThat(b.get()).isEqualTo((byte) 3);
            int enctype = b.getShort();
            enctypes.add(enctype);
            int keyLength = b.getShort();
            assertThat(keyLength).isEqualTo(enctype == 18 ? 32 : 16);
            b.position(b.position() + keyLength);
            assertThat(b.getInt()).isEqualTo(3);
            assertThat(b.position()).isEqualTo(end);
        }
        assertThat(enctypes).containsExactly(18, 17);
    }

    private static String string(ByteBuffer b) {
        byte[] bytes = new byte[b.getShort()];
        b.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    public static String randomRoot() {
        byte[] root = new byte[32];
        new SecureRandom().nextBytes(root);
        return HEX.formatHex(root);
    }

    // --- the real KDC -------------------------------------------------------------------------------------------------

    public static boolean dockerHasImage(String image) {
        try {
            Process p = new ProcessBuilder("docker", "image", "inspect", "--format", "{{.Id}}", image).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public record Result(int exit, String output) {
    }

    public static Result docker(List<String> args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(args);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return new Result(-1, out);
        }
        return new Result(process.exitValue(), out);
    }

    @Test
    @DisplayName("vrai KDC : kinit -k -t avec la keytab de Java, un principal run et un service au kvno 3 ; une autre keytab refusée")
    void kinitAgainstTheRealKdc(@TempDir Path dir) throws Exception {
        assumeTrue(dockerHasImage(IMAGE), "Docker ou l'image " + IMAGE + " absent (runtime-images/kdc)");
        String realm = "ACME.GRAAL.TEST";
        String run = "run/" + UUID.randomUUID();
        String service = "hive/hms.acme.svc.cluster.local";
        String root = randomRoot();
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path rootFile = dir.resolve("root");
        Files.writeString(rootFile, root + "\n");
        Files.write(dir.resolve("run.keytab"), KdcKeys.keytab(root, realm, run, 1));
        Files.write(dir.resolve("service.keytab"), KdcKeys.keytab(root, realm, service, 3));
        Files.write(dir.resolve("stale.keytab"), KdcKeys.keytab(root, realm, service, 2));
        Files.write(dir.resolve("foreign.keytab"), KdcKeys.keytab(randomRoot(), realm, run, 1));
        for (String f : List.of("root", "run.keytab", "service.keytab", "stale.keytab", "foreign.keytab")) {
            Files.setPosixFilePermissions(dir.resolve(f), PosixFilePermissions.fromString("rw-r--r--"));
        }
        String name = "graal-kdckeys-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            Result started = docker(List.of("run", "-d", "--name", name, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--tmpfs", "/var/lib/graal-kdc:rw,mode=1777", "--tmpfs", "/tmp:rw,mode=1777",
                    "-v", rootFile + ":/etc/graal-kdc/root:ro", "-v", dir + ":/kt:ro",
                    "-e", "GRAAL_KDC_REALM=" + realm, "-e", "GRAAL_KDC_PRINCIPALS=" + run + ":1 " + service + ":3", IMAGE));
            assertThat(started.exit()).as(started.output()).isZero();
            boolean up = false;
            for (int i = 0; i < 60 && !up; i++) {
                up = docker(List.of("logs", name)).output().contains("commencing operation");
                if (!up) {
                    Thread.sleep(500);
                }
            }
            assertThat(up).as(docker(List.of("logs", name)).output()).isTrue();

            Result runKinit = exec(name, "kinit -k -t /kt/run.keytab " + run + "@" + realm + " && klist");
            assertThat(runKinit.exit()).as(runKinit.output()).isZero();
            assertThat(runKinit.output()).contains("krbtgt/" + realm + "@" + realm);

            Result serviceTicket = exec(name, "kinit -k -t /kt/run.keytab " + run + "@" + realm
                    + " && kvno -k /kt/service.keytab " + service + "@" + realm);
            assertThat(serviceTicket.exit()).as(serviceTicket.output()).isZero();
            assertThat(serviceTicket.output()).contains("kvno = 3").contains("keytab entry valid");

            Result serviceKinit = exec(name, "kinit -k -t /kt/service.keytab " + service + "@" + realm);
            assertThat(serviceKinit.exit()).as(serviceKinit.output()).isZero();

            assertThat(exec(name, "kinit -k -t /kt/stale.keytab " + service + "@" + realm).exit()).as("ancienne génération").isNotZero();
            assertThat(exec(name, "kinit -k -t /kt/foreign.keytab " + run + "@" + realm).exit()).as("autre clé racine").isNotZero();
        } finally {
            docker(List.of("rm", "-f", name));
        }
    }

    @Test
    @DisplayName("confiance (KG3) : le mot de passe de confiance de Java est celui de l'image (même dérivation, mêmes règles)")
    void trustPasswordRules() {
        String root = randomRoot();
        String password = KdcKeys.trustPassword(root, "ACME.GRAAL", "AD.ACME.FR", 2);
        assertThat(password).matches("^[0-9a-f]{64}$").isEqualTo(KdcKeys.secret(root, "trust|ACME.GRAAL|AD.ACME.FR|2"));
        assertThat(KdcKeys.trustPassword(root, "ACME.GRAAL", "AD.ACME.FR", 3)).isNotEqualTo(password);
        assertThat(KdcKeys.trustPassword(randomRoot(), "ACME.GRAAL", "AD.ACME.FR", 2)).isNotEqualTo(password);
        assertThatThrownBy(() -> KdcKeys.trustPassword(root, "ACME.GRAAL", "ACME.GRAAL", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KdcKeys.trustPassword(root, "ACME.GRAAL", "ad.acme.fr", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KdcKeys.trustPassword(root, "ACME.GRAAL", "AD.ACME.FR", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("vrai KDC (KG3) : krbtgt/REALM@PARTENAIRE aux kvno 1 et 2 = string2key du mot de passe de confiance de Java, AES seul ; aucun krbtgt sortant")
    void trustKeysOfTheRealKdc(@TempDir Path dir) throws Exception {
        assumeTrue(dockerHasImage(IMAGE), "Docker ou l'image " + IMAGE + " absent (runtime-images/kdc)");
        String realm = "ACME.GRAAL.TEST";
        String partner = "AD.ACME.TEST";
        String root = randomRoot();
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path rootFile = dir.resolve("root");
        Files.writeString(rootFile, root + "\n");
        Files.setPosixFilePermissions(rootFile, PosixFilePermissions.fromString("rw-r--r--"));
        String name = "graal-kdctrust-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            Result started = docker(List.of("run", "-d", "--name", name, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--tmpfs", "/var/lib/graal-kdc:rw,mode=1777", "--tmpfs", "/tmp:rw,mode=1777", "-v", rootFile + ":/etc/graal-kdc/root:ro",
                    "-e", "GRAAL_KDC_REALM=" + realm, "-e", "GRAAL_KDC_PRINCIPALS=", "-e", "GRAAL_KDC_TRUSTS=" + partner + ":in:2:1", IMAGE));
            assertThat(started.exit()).as(started.output()).isZero();
            boolean up = false;
            for (int i = 0; i < 60 && !up; i++) {
                up = docker(List.of("logs", name)).output().contains("commencing operation");
                if (!up) {
                    Thread.sleep(500);
                }
            }
            assertThat(up).as(docker(List.of("logs", name)).output()).isTrue();
            // Une image antérieure au lot KG3 ignore GRAAL_KDC_TRUSTS : sautée (la CI de l'image et smoke.sh la prouvent).
            assumeTrue(docker(List.of("logs", name)).output().contains("1 confiance(s)"), "l'image " + IMAGE + " est antérieure au lot KG3");
            String principal = "krbtgt/" + realm + "@" + partner;
            Result keys = docker(List.of("exec", "-e", "KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf", "-e", "KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf",
                    name, "bash", "-c", "kadmin.local -r " + realm + " -q 'ktadd -norandkey -k /tmp/trust.keytab " + principal + "' >/dev/null 2>&1"
                            + " && klist -K -e -k /tmp/trust.keytab"));
            assertThat(keys.exit()).as(keys.output()).isZero();
            String salt = KdcKeys.salt(partner, "krbtgt/" + realm);
            for (int kvno : List.of(1, 2)) {
                String password = KdcKeys.trustPassword(root, realm, partner, kvno);
                assertThat(keys.output())
                        .contains(kvno + " " + principal + " (aes256-cts-hmac-sha1-96)  (0x" + HEX.formatHex(KdcKeys.stringToKey(password, salt, 32, 4096)) + ")")
                        .contains(kvno + " " + principal + " (aes128-cts-hmac-sha1-96)  (0x" + HEX.formatHex(KdcKeys.stringToKey(password, salt, 16, 4096)) + ")");
            }
            assertThat(keys.output()).doesNotContain("arcfour").doesNotContain("des3").doesNotContain("des-cbc").doesNotContain("camellia");
            Result outbound = docker(List.of("exec", "-e", "KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf", "-e", "KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf",
                    name, "kadmin.local", "-r", realm, "-q", "getprinc krbtgt/" + partner + "@" + realm));
            assertThat(outbound.output()).contains("does not exist");
        } finally {
            docker(List.of("rm", "-f", name));
        }
    }

    private static Result exec(String container, String script) throws IOException, InterruptedException {
        return docker(List.of("exec", "-e", "KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf", "-e", "KRB5CCNAME=FILE:/tmp/cc-" + UUID.randomUUID(),
                container, "bash", "-c", script));
    }
}
