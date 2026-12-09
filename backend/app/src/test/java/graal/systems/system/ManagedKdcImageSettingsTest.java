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
 * Revue du relais KKDCP (2026-11-27) : le nouvel essai de {@code TcpManagedKdcRelayAdapter} renvoie au KDC une requête
 * qu'il a peut-être déjà reçue. Ce n'est sans effet QUE parce que le {@code kdc.conf} rendu par l'image
 * ({@code runtime-images/kdc/graal-kdc.sh}) porte, dans {@code [dbdefaults]}, {@code disable_lockout = true} (un AS-REQ
 * rejoué dont la pré-authentification échoue ne compte pas vers le verrouillage du principal, qui n'est jamais vérifié)
 * et {@code disable_last_success = true} (un AS-REQ accordé n'écrit pas « dernière authentification réussie » : la base
 * n'est jamais écrite par un échange). Ce test fige ces deux lignes dans le gabarit du {@code kdc.conf}.
 */
class ManagedKdcImageSettingsTest {

    private static final Path KDC_DIR = Path.of(System.getProperty("rootroot.basedir", "..")).resolve("../runtime-images/kdc");

    @Test
    @DisplayName("2026-11-27 : le kdc.conf de l'image garde disable_lockout et disable_last_success dans [dbdefaults] — sans eux, le nouvel essai du relais KKDCP n'est plus sans effet")
    void theKdcConfOfTheImageMakesTheRelayRetryHarmless() throws Exception {
        // The CI clone of graal-api is sparse: without runtime-images/kdc in it, nothing to read (locally, always there).
        assumeTrue(Files.isDirectory(KDC_DIR), "runtime-images/kdc absent du clone (clone partiel de la CI)");
        Path script = KDC_DIR.resolve("graal-kdc.sh");
        assertThat(script).as("runtime-images/kdc/graal-kdc.sh, le contrat de l'image du KDC géré").exists();
        List<String> dbdefaults = section(kdcConf(Files.readAllLines(script)), "[dbdefaults]");
        String why = "le relais KKDCP (TcpManagedKdcRelayAdapter) renvoie au KDC une requête sans réponse : sans cette ligne "
                + "dans [dbdefaults] du kdc.conf de graal-kdc.sh, un rejeu compte vers le verrouillage d'un principal ou écrit "
                + "dans la base du KDC. Retirer la ligne exige de retirer d'abord le nouvel essai du relais (ADR 0114)";
        assertThat(dbdefaults).as(why).contains("disable_lockout = true");
        assertThat(dbdefaults).as(why).contains("disable_last_success = true");
    }

    @Test
    @DisplayName("DK1 (ADR 0125) : chaque principal de la liste (run, service, utilisateur créé d'avance) est créé en +requires_preauth — pas d'AS-REP roasting ; seuls les krbtgt inter-realms (KG3) n'en portent pas")
    void everyListedPrincipalRequiresPreauthentication() throws Exception {
        assumeTrue(Files.isDirectory(KDC_DIR), "runtime-images/kdc absent du clone (clone partiel de la CI)");
        List<String> addprinc = Files.readAllLines(KDC_DIR.resolve("graal-kdc.sh")).stream()
                .map(String::trim)
                .filter(line -> line.contains("'addprinc "))
                .toList();
        assertThat(addprinc).as("les addprinc de graal-kdc.sh (principaux de la liste et krbtgt des confiances)").hasSizeGreaterThanOrEqualTo(3);
        for (String line : addprinc) {
            if (line.contains(" krbtgt/")) {
                // krbtgt/REALM@PARTENAIRE : un principal de service du KDC lui-même, jamais un client d'AS-REQ.
                continue;
            }
            assertThat(line).as("graal-kdc.sh : un principal de GRAAL_KDC_PRINCIPALS sans +requires_preauth serait exposé à "
                    + "l'AS-REP roasting par le relais KKDCP (ADR 0114, 2026-11-11 ; ADR 0125 §4)").contains("+requires_preauth");
        }
        assertThat(addprinc).as("le principal :sso d'un utilisateur (DK1 : créé d'avance) : sans clé, pré-authentifié")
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
                ? "le heredoc du kdc.conf de graal-kdc.sh ne se termine pas par « CONF »"
                : "graal-kdc.sh n'écrit plus le kdc.conf par « cat > \"$KRB5_KDC_PROFILE\" <<CONF » : relire ce test");
    }

    /** The lines of one section of the kdc.conf, until the next section. */
    private static List<String> section(List<String> conf, String name) {
        int start = conf.indexOf(name);
        assertThat(start).as("section " + name + " absente du kdc.conf de graal-kdc.sh").isNotNegative();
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
