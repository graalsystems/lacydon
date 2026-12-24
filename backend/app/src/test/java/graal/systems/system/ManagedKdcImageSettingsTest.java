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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Review of the KKDCP relay (2026-11-27): the retry of {@code TcpManagedKdcRelayAdapter} sends the KDC a request
 * that it may have already received. It is harmless ONLY because the {@code kdc.conf} rendered by the image
 * ({@code runtime-images/kdc/graal-kdc.sh}) carries, in {@code [dbdefaults]}, {@code disable_lockout = true} (a
 * replayed AS-REQ whose pre-authentication fails does not count toward locking the principal, which is never
 * checked) and {@code disable_last_success = true} (a granted AS-REQ does not write "last successful
 * authentication": the database is never written by an exchange). This test pins these two lines in the
 * {@code kdc.conf} template.
 */
class ManagedKdcImageSettingsTest {

    private static final Path KDC_DIR = Path.of(System.getProperty("rootroot.basedir", "..")).resolve("../runtime-images/kdc");

    @Test
    @DisplayName("2026-11-27: the image's kdc.conf keeps disable_lockout and disable_last_success in [dbdefaults] — without them, the retry of the KKDCP relay is no longer without effect")
    void theKdcConfOfTheImageMakesTheRelayRetryHarmless() throws Exception {
        // The CI clone of graal-api is sparse: without runtime-images/kdc in it, nothing to read (locally, always there).
        assumeTrue(Files.isDirectory(KDC_DIR), "runtime-images/kdc absent from the clone (partial CI clone)");
        Path script = KDC_DIR.resolve("graal-kdc.sh");
        assertThat(script).as("runtime-images/kdc/graal-kdc.sh, the contract of the managed KDC image").exists();
        List<String> dbdefaults = section(kdcConf(Files.readAllLines(script)), "[dbdefaults]");
        String why = "the KKDCP relay (TcpManagedKdcRelayAdapter) sends a request without an answer back to the KDC: without this line "
                + "in [dbdefaults] of graal-kdc.sh's kdc.conf, a replay counts toward locking a principal or writes "
                + "to the KDC database. Removing the line requires first removing the relay's retry (ADR 0114)";
        assertThat(dbdefaults).as(why).contains("disable_lockout = true");
        assertThat(dbdefaults).as(why).contains("disable_last_success = true");
    }

    @Test
    @DisplayName("DK1 (ADR 0125): each principal of the list (run, service, user created in advance) is created with +requires_preauth — no AS-REP roasting; only the inter-realm krbtgt (KG3) do not carry it")
    void everyListedPrincipalRequiresPreauthentication() throws Exception {
        assumeTrue(Files.isDirectory(KDC_DIR), "runtime-images/kdc absent from the clone (partial CI clone)");
        List<String> addprinc = Files.readAllLines(KDC_DIR.resolve("graal-kdc.sh")).stream()
                .map(String::trim)
                .filter(line -> line.contains("'addprinc "))
                .toList();
        assertThat(addprinc).as("the addprinc commands of graal-kdc.sh (principals of the list and krbtgt of the trusts)").hasSizeGreaterThanOrEqualTo(3);
        for (String line : addprinc) {
            if (line.contains(" krbtgt/")) {
                // krbtgt/REALM@PARTNER: a service principal of the KDC itself, never an AS-REQ client.
                continue;
            }
            assertThat(line).as("graal-kdc.sh: a principal of GRAAL_KDC_PRINCIPALS without +requires_preauth would be exposed to "
                    + "AS-REP roasting through the KKDCP relay (ADR 0114, 2026-11-11; ADR 0125 §4)").contains("+requires_preauth");
        }
        assertThat(addprinc).as("a user's :sso principal (DK1: created in advance): without a key, pre-authenticated")
                .anyMatch(line -> line.contains("-nokey") && line.contains("+requires_preauth"));
    }

    /** The lines of the heredoc that writes {@code $KRB5_KDC_PROFILE} (the kdc.conf), trimmed. */
    private static List<String> kdcConf(List<String> script) {
        List<String> conf = new ArrayList<>();
        boolean in = false;
        for (String line : script) {
            if (!in && line.startsWith("cat > \"$KRB5_KDC_PROFILE\" <<CONF")) {
                in = true;
            } else if (in && line.equals("CONF")) {
                return conf;
            } else if (in) {
                conf.add(line.trim());
            }
        }
        throw new AssertionError(in
                ? "the kdc.conf heredoc of graal-kdc.sh does not end with “CONF”"
                : "graal-kdc.sh no longer writes kdc.conf with “cat > \"$KRB5_KDC_PROFILE\" <<CONF”: review this test");
    }

    /** The lines of one section of the kdc.conf, until the next section. */
    private static List<String> section(List<String> conf, String name) {
        int start = conf.indexOf(name);
        assertThat(start).as("section " + name + " absent from the kdc.conf of graal-kdc.sh").isNotNegative();
        List<String> lines = new ArrayList<>();
        for (String line : conf.subList(start + 1, conf.size())) {
            if (line.startsWith("[")) {
                break;
            }
            lines.add(line);
        }
        return lines;
    }
}
