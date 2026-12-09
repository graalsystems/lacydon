package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.BashOptions;
import io.fabric8.kubernetes.api.model.ContainerStateBuilder;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR 0114, lot K1 : le script des deux conteneurs Kerberos du run ({@code kerberos-ticket.sh}), EXTRAIT du Job rendu
 * par {@code job.yaml.ftl}, joué par {@code /bin/sh} avec l'environnement que le pod recevrait (le {@code secretKeyRef}
 * remplacé par la keytab) et de FAUX {@code kinit}/{@code klist} en tête du {@code PATH} : le faux {@code kinit} écrit
 * un « cache » qui porte ses heures de début et de fin (durée {@code FAKE_LIFE}), ou échoue avec le message de MIT
 * 1.21.3 relevé le 2026-11-22 ({@code FAKE_ERROR}) ; le faux {@code klist} imprime la ligne du TGT comme MIT. Le vrai
 * MIT (busybox, {@code date -D}) est joué sur k3d par {@code ManagedKdcK3dLiveTest}.
 *
 * <p>Environnement VIDÉ, entrée sur /dev/null, sortie dans un fichier : en CI (eclipse-temurin), un script qui hérite de
 * l'environnement de la JVM attendait jusqu'au délai (mémoire du banc KDC, #732).</p>
 */
class KerberosTicketScriptTest {

    private static final Path SH = Path.of("/bin/sh");
    private static final String KEYTAB = Base64.getEncoder().encodeToString("keytab-de-test".getBytes(StandardCharsets.US_ASCII));

    @TempDir
    Path dir;
    private Path bin;
    private Path krb5;
    private Path keytab;
    private Path termination;
    private Path calls;
    private List<String> command;
    private Map<String, String> initEnv;
    private Map<String, String> renewEnv;
    /** ADR 0114, lot K2 (PR 3) : le même Job rendu pour une identité `password`. */
    private List<String> passwordCommand;
    private Map<String, String> passwordInitEnv;
    private Map<String, String> passwordRenewEnv;
    /** Le mot de passe (espaces, dollar, guillemet : le script n'y touche pas) et son base64, valeur de GRAAL_KRB5_PASSWORD. */
    static final String PASSWORD = "S3cr3t pa$$ \"word\"";
    static final String PASSWORD_B64 = Base64.getEncoder().encodeToString(PASSWORD.getBytes(StandardCharsets.UTF_8));

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(SH), "/bin/sh absent");
        this.bin = Files.createDirectories(this.dir.resolve("bin"));
        this.krb5 = Files.createDirectories(this.dir.resolve("krb5"));
        this.keytab = Files.createDirectories(this.dir.resolve("krb5-keytab"));
        this.termination = this.dir.resolve("termination-log");
        this.calls = this.dir.resolve("kinit.calls");
        // Le faux kinit : `-c FILE:<cache>` reçu, un appel noté, puis le cache « début fin » ou le message d'échec.
        fake("kinit", """
                #!/bin/sh
                echo call >> "$FAKE_CALLS"
                [ -z "${FAKE_KINIT_SLEEP:-}" ] || sleep "$FAKE_KINIT_SLEEP"
                cache=""
                usekt=0
                while [ "$#" -gt 0 ]; do case "$1" in -c) cache="${2#FILE:}"; shift 2 ;; -k) usekt=1; shift ;; --) shift; break ;; *) shift ;; esac; done
                # Identité `password` (lot K2) : le mot de passe arrive sur l'ENTRÉE, une ligne, jamais en argument.
                if [ "$usekt" = 0 ]; then
                  IFS= read -r pw || [ -n "$pw" ] || { echo "kinit: Pre-authentication failed: Cannot read password while getting initial credentials" >&2; exit 1; }
                  [ -z "${FAKE_SEEN:-}" ] || printf '%s' "$pw" > "$FAKE_SEEN"
                  [ "$pw" = "${FAKE_PASSWORD:-}" ] || { echo "kinit: Password incorrect while getting initial credentials" >&2; exit 1; }
                fi
                if [ -n "${FAKE_FAIL_AFTER:-}" ] && [ "$(wc -l < "$FAKE_CALLS")" -gt "$FAKE_FAIL_AFTER" ]; then FAKE_ERROR="${FAKE_ERROR:-kinit: Cannot contact any KDC for realm 'ACME.GRAAL' while getting initial credentials}"; fi
                if [ -n "${FAKE_ERROR:-}" ]; then echo "$FAKE_ERROR" >&2; exit 1; fi
                [ "$1" = "run/projet@ACME.GRAAL" ] || { echo "kinit: mauvais principal $1" >&2; exit 1; }
                now=$(($(date +%s) - ${FAKE_PAST:-0})); echo "$now $((now + ${FAKE_LIFE:-36000}))" > "$cache"
                """);
        fake("klist", """
                #!/bin/sh
                [ -z "${FAKE_KLIST_FAIL:-}" ] || { echo "klist: format inconnu" >&2; exit 1; }
                cache=""
                while [ "$#" -gt 0 ]; do case "$1" in -c) cache="${2#FILE:}"; shift 2 ;; *) shift ;; esac; done
                [ -s "$cache" ] || { echo "klist: No credentials cache found" >&2; exit 1; }
                read s e < "$cache"
                echo "Ticket cache: FILE:$cache"
                echo "Default principal: run/projet@ACME.GRAAL"
                echo ""
                echo "Valid starting     Expires            Service principal"
                echo "$(date -d "@$s" '+%m/%d/%y %H:%M:%S')  $(date -d "@$e" '+%m/%d/%y %H:%M:%S')  krbtgt/ACME.GRAAL@ACME.GRAAL"
                """);

        List<Map<String, Object>> inits = inits(false);
        this.initEnv = env(inits, "kinit");
        this.renewEnv = env(inits, "krb5-renew");
        this.command = (List<String>) inits.stream().filter(c -> "kinit".equals(c.get("name"))).findFirst().orElseThrow().get("command");
        assertThat(this.command.subList(0, 2)).containsExactly("/bin/sh", "-c");
        List<Map<String, Object>> passwordInits = inits(true);
        this.passwordInitEnv = env(passwordInits, "kinit");
        this.passwordRenewEnv = env(passwordInits, "krb5-renew");
        this.passwordCommand = (List<String>) passwordInits.stream().filter(c -> "kinit".equals(c.get("name"))).findFirst().orElseThrow().get("command");
    }

    /** Les init-containers du Job rendu par job.yaml.ftl, pour une keytab ou (lot K2) un mot de passe. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> inits(boolean password) {
        BashOptions bash = new BashOptions();
        bash.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        bash.setLines(List.of("true"));
        bash.setInstanceType("Standard_General_G4_v1");
        Map<String, Object> root = TemplateComplianceTest.model(bash);
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> kerberos = new LinkedHashMap<>();
        kerberos.put("principal", "run/projet@ACME.GRAAL");
        kerberos.put("krb5Conf", KerberosConnections.krb5Conf("ACME.GRAAL", List.of("kdc.acme.svc.cluster.local:88")));
        if (password) {
            kerberos.put("password", true);
        }
        root.put(KerberosConnections.MODEL, kerberos);
        String rendered = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("job.yaml.ftl", TemplateTypes.withJobType(root));
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("spec")).get("template")).get("spec");
        return (List<Map<String, Object>>) pod.get("initContainers");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> env(List<Map<String, Object>> inits, String name) {
        Map<String, String> env = new LinkedHashMap<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) inits.stream().filter(c -> name.equals(c.get("name"))).findFirst().orElseThrow().get("env")) {
            env.put(String.valueOf(e.get("name")), e.containsKey("value") ? String.valueOf(e.get("value"))
                    : "GRAAL_KRB5_PASSWORD".equals(e.get("name")) ? PASSWORD_B64 : KEYTAB);
        }
        return env;
    }

    private void fake(String name, String body) throws Exception {
        Path f = this.bin.resolve(name);
        Files.writeString(f, body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwx------"));
    }

    private ProcessBuilder builder(Map<String, String> podEnv, Map<String, String> extra) throws Exception {
        Path script = this.dir.resolve("kerberos-ticket.sh");
        // Le script est le MÊME pour une keytab et un mot de passe (inclus tel quel) : seul l'environnement change.
        Files.writeString(script, (podEnv == this.passwordInitEnv || podEnv == this.passwordRenewEnv ? this.passwordCommand : this.command).get(2),
                StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder(SH.toString(), script.toString()).directory(this.dir.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                .redirectOutput(this.dir.resolve("out.log").toFile()).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", this.bin + ":/usr/local/bin:/usr/bin:/bin");
        env.put("TZ", "UTC");
        env.put("LANG", "C");
        env.putAll(podEnv);
        env.put("GRAAL_KRB5_DIR", this.krb5.toString());
        env.put("GRAAL_KRB5_KEYTAB_DIR", this.keytab.toString());
        env.put("GRAAL_KRB5_TERMINATION", this.termination.toString());
        env.put("GRAAL_KRB5_RETRY_SECONDS", "0");
        // La marge de 240 s avant l'échéance l'emporterait sur le tiers restant des tickets de quelques secondes de ces
        // tests : coupée ici, mesurée par renewKeepsAMarginBeforeExpiry.
        env.put("GRAAL_KRB5_RENEW_MARGIN", "0");
        env.put("FAKE_CALLS", this.calls.toString());
        env.putAll(extra);
        // « <unset> » : la variable n'est pas posée (le défaut du script s'applique).
        env.values().removeIf("<unset>"::equals);
        return pb;
    }

    record Run(int exit, String out) {
    }

    private Run init(Map<String, String> extra) throws Exception {
        Process p = builder(this.initEnv, extra).start();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).as("kinit se termine").isTrue();
        return new Run(p.exitValue(), Files.readString(this.dir.resolve("out.log")));
    }

    private String termination() throws Exception {
        return Files.exists(this.termination) ? Files.readString(this.termination) : "";
    }

    private int calls() throws Exception {
        return Files.exists(this.calls) ? Files.readAllLines(this.calls).size() : 0;
    }

    @Test
    @DisplayName("init : krb5.conf 0444, keytab 0400 dans SON volume, cache 0640 renommé ; aucune raison écrite")
    void initOpensTheTicket() throws Exception {
        Run r = init(Map.of());
        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(r.out()).contains("ticket du run ouvert pour run/projet@ACME.GRAAL (valable jusqu'au 20");
        assertThat(Files.readString(this.krb5.resolve("krb5.conf"))).contains("default_realm = ACME.GRAAL", "permitted_enctypes = " + Krb5Conf.AES);
        assertThat(Files.getPosixFilePermissions(this.krb5.resolve("krb5.conf"))).isEqualTo(perms("r--r--r--"));
        assertThat(Files.getPosixFilePermissions(this.krb5.resolve("ccache"))).isEqualTo(perms("rw-r-----"));
        assertThat(Files.getPosixFilePermissions(this.keytab.resolve("run.keytab"))).isEqualTo(perms("r--------"));
        assertThat(Files.readString(this.keytab.resolve("run.keytab"))).isEqualTo("keytab-de-test");
        assertThat(this.krb5.resolve(".ccache.new")).doesNotExist();
        assertThat(termination()).isEmpty();
        assertThat(r.out()).doesNotContain(KEYTAB, "keytab-de-test");
    }

    @Test
    @DisplayName("init : chaque panne de MIT a sa raison nommée, sortie 3 (le Job échoue aussitôt), keytab effacée")
    void initNamesTheFailure() throws Exception {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("kinit: Client 'run/projet@ACME.GRAAL' not found in Kerberos database while getting initial credentials", "KERBEROS_PRINCIPAL_UNKNOWN");
        cases.put("kinit: Preauthentication failed while getting initial credentials", "KERBEROS_KEY_MISMATCH");
        cases.put("kinit: Clock skew too great while getting initial credentials", "KERBEROS_CLOCK_SKEW");
        cases.put("kinit: KDC has no support for encryption type while getting initial credentials", "KERBEROS_ENCTYPE_REFUSED");
        cases.put("kinit: Keytab contains no suitable keys for run/projet@ACME.GRAAL while getting initial credentials", "KERBEROS_KEYTAB_NO_KEY");
        cases.put("kinit: Pre-authentication failed: No key table entry found for run/projet@ACME.GRAAL while getting initial credentials", "KERBEROS_KEYTAB_NO_KEY");
        cases.put("kinit: Pre-authentication failed: Unsupported key table format version number while getting initial credentials", "KERBEROS_KEYTAB_INVALID");
        cases.put("kinit: Cannot find KDC for realm \"ACME.GRAAL\" while getting initial credentials", "KERBEROS_REALM_UNKNOWN");
        cases.put("kinit: Client's credentials have been revoked while getting initial credentials", "KERBEROS_PRINCIPAL_DISABLED");
        cases.put("kinit: quelque chose d'autre", "KERBEROS_KINIT_FAILED");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            Files.deleteIfExists(this.calls);
            Files.deleteIfExists(this.termination);
            Run r = init(Map.of("FAKE_ERROR", c.getKey(), "GRAAL_KRB5_TRIES", "2"));
            assertThat(r.exit()).as(c.getKey() + "\n" + r.out()).isEqualTo(3);
            assertThat(termination()).as(c.getKey()).isEqualTo(c.getValue() + ": " + c.getKey());
            assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.KINIT)).as(c.getKey())
                    .hasValueSatisfying(f -> assertThat(f.code()).isEqualTo(c.getValue()));
            assertThat(this.keytab.resolve("run.keytab")).as("keytab effacée : " + c.getKey()).doesNotExist();
            // Principal inconnu : réessayé (KDC géré en cours de rollout) ; le reste : un seul essai.
            assertThat(calls()).as(c.getKey()).isEqualTo("KERBEROS_PRINCIPAL_UNKNOWN".equals(c.getValue()) ? 2 : 1);
        }
    }

    @Test
    @DisplayName("init : un KDC injoignable est réessayé puis sort en 4 (les essais du job s'appliquent) ; keytab illisible : 3")
    void initRetriesAnUnreachableKdc() throws Exception {
        Run r = init(Map.of("FAKE_ERROR", "kinit: Cannot contact any KDC for realm 'ACME.GRAAL' while getting initial credentials",
                "GRAAL_KRB5_TRIES", "3"));
        assertThat(r.exit()).as(r.out()).isEqualTo(4);
        assertThat(calls()).isEqualTo(3);
        assertThat(r.out()).contains("KERBEROS_KDC_UNREACHABLE, nouvel essai (1/3)", "nouvel essai (2/3)");
        assertThat(termination()).startsWith("KERBEROS_KDC_UNREACHABLE: kinit: Cannot contact any KDC");

        Files.deleteIfExists(this.termination);
        Map<String, String> bad = new LinkedHashMap<>(this.initEnv);
        bad.put("GRAAL_KRB5_KEYTAB", "pas du base64 !");
        Process p = builder(bad, Map.of()).start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isEqualTo(3);
        assertThat(termination()).isEqualTo("KERBEROS_KEYTAB_INVALID: unreadable keytab (base64 of the run Secret)");
    }

    @Test
    @DisplayName("renew : refait un ticket au tiers restant de sa vie, plusieurs fois ; SIGTERM → sortie 0 rapide, keytab effacée")
    void renewRenewsBeforeExpiryAndStopsOnSigterm() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "6")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "6", "GRAAL_KRB5_RENEW_RETRY_MIN", "1")).start();
        TimeUnit.MILLISECONDS.sleep(9_500);
        long before = System.nanoTime();
        p.destroy(); // SIGTERM : ce que le kubelet envoie aux sidecars quand le conteneur principal a fini
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).as("le sidecar s'arrête au SIGTERM").isTrue();
        long stopMs = (System.nanoTime() - before) / 1_000_000;
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(stopMs).as("arrêt sans attendre la fin du sommeil").isLessThan(3_000);
        // 6 s de vie, renouvelé à 4 s : au moins deux renouvellements en 9,5 s, et pas un de plus que la vie ne l'exige.
        assertThat(calls()).as(out).isBetween(2, 3);
        assertThat(out).contains("ticket renouvelé pour run/projet@ACME.GRAAL, valable jusqu'au", "fin du run, keytab effacée");
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
        assertThat(termination()).isEmpty();
    }

    /**
     * Lot K1, seconde partie (banc du 2026-11-23) : Hadoop ne relit le cache qu'une fois par minute ; le sidecar renouvelle
     * donc au plus tard GRAAL_KRB5_RENEW_MARGIN avant l'échéance, même si le tiers restant tombe plus tard. Ticket de 6 s,
     * marge de 5 s : renouvelé dès 1 s de vie (borné par le minimum d'une seconde entre deux kinit), au lieu de 4 s.
     */
    @Test
    @DisplayName("renew : au plus tard GRAAL_KRB5_RENEW_MARGIN avant l'échéance, même avant le tiers restant")
    void renewKeepsAMarginBeforeExpiry() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "6")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "6", "GRAAL_KRB5_RENEW_RETRY_MIN", "1",
                "GRAAL_KRB5_RENEW_MARGIN", "5")).start();
        TimeUnit.MILLISECONDS.sleep(6_500);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        // Au tiers restant : 1 ou 2 renouvellements en 6,5 s ; avec la marge de 5 s : un par seconde environ.
        assertThat(calls()).as(out).isGreaterThanOrEqualTo(4);
    }

    /**
     * 2026-11-24 : un Active Directory (Samba 4.20.6, mesuré) refuse tout ticket de service demandé avec un TGT à 120 s ou
     * moins de sa fin, et Hadoop ne relit le cache qu'une fois par minute : la marge PAR DÉFAUT est de 240 s. Ticket de
     * 245 s, sans GRAAL_KRB5_RENEW_MARGIN : renouvelé vers 5 s de vie (marge de 240 s) — au tiers restant (163 s), ou avec
     * l'ancienne marge de 90 s (155 s), aucun renouvellement dans les 9 s du test.
     */
    @Test
    @DisplayName("renew : par défaut, au plus tard 240 s avant l'échéance (un AD refuse un TGT à 2 min de sa fin)")
    void renewDefaultMarginCoversTheTwoMinuteFloorOfAnActiveDirectory() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "245")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "245", "GRAAL_KRB5_RENEW_RETRY_MIN", "1",
                "GRAAL_KRB5_RENEW_MARGIN", "<unset>")).start();
        TimeUnit.MILLISECONDS.sleep(9_000);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(calls()).as(out).isBetween(1, 2);
        assertThat(out).contains("ticket renouvelé pour run/projet@ACME.GRAAL");
    }

    /**
     * Contre-revue sécurité du 2026-11-23, n° 1 : une clé fausse (mot de passe du compte changé dans l'AD pendant le run)
     * ne se corrige pas en relançant ; chaque nouvel essai serait un « Preauthentication failed » de plus, dans chaque pod,
     * et un AD verrouille le compte du client. Le sidecar n'essaie qu'UNE fois, garde la raison et efface la keytab.
     */
    @Test
    @DisplayName("renew : une panne définitive (clé fausse) n'est jamais réessayée ; raison tenue, keytab effacée, SIGTERM → 0")
    void renewNeverRetriesADefinitiveFailure() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "3")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "3", "FAKE_FAIL_AFTER", "0", "GRAAL_KRB5_RENEW_RETRY_MIN", "1",
                "GRAAL_KRB5_RENEW_RETRY_MAX", "2",
                "FAKE_ERROR", "kinit: Preauthentication failed while getting initial credentials")).start();
        TimeUnit.MILLISECONDS.sleep(7_500);
        String message = termination();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(calls()).as("un seul essai en 7,5 s (sans la règle : un par seconde ou deux) — " + out).isEqualTo(1);
        assertThat(message).startsWith("KERBEROS_KEY_MISMATCH: 1 failed attempt(s)");
        assertThat(out).contains("KERBEROS_KEY_MISMATCH est définitif, plus aucun renouvellement");
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    @Test
    @DisplayName("renew : un renouvellement en échec est réessayé et sa raison nommée tenue dans le message de fin ; revenu, effacée")
    void renewNamesARenewalFailure() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "3")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "3", "FAKE_FAIL_AFTER", "0", "GRAAL_KRB5_RENEW_RETRY_MIN", "1",
                "GRAAL_KRB5_RENEW_RETRY_MAX", "2")).start();
        TimeUnit.MILLISECONDS.sleep(7_500);
        String message = termination();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(message).as(out).startsWith("KERBEROS_KDC_UNREACHABLE: ").contains("failed attempt(s), the ticket is valid until 20",
                "Cannot contact any KDC");
        assertThat(calls()).as("réessayé (1 s, puis 2 s)").isGreaterThanOrEqualTo(3);
        assertThat(KerberosRunFailures.parse(message, KerberosRunFailures.RENEW)).hasValueSatisfying(f -> assertThat(f.eventMessage())
                .startsWith("Kerberos ticket renewal failed (KERBEROS_KDC_UNREACHABLE): no KDC of the realm answered over TCP"));
        assertThat(out).contains("KERBEROS_KDC_UNREACHABLE, renouvellement en échec (1)");
    }

    @Test
    @DisplayName("renew : durée du ticket illisible → un ticket, puis un par intervalle fixe, jamais une rafale vers le KDC")
    void renewIsBoundedWhenTheLifetimeIsUnreadable() throws Exception {
        assertThat(init(Map.of()).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_KLIST_FAIL", "1", "GRAAL_KRB5_BLIND_RENEW_SECONDS", "2")).start();
        TimeUnit.MILLISECONDS.sleep(5_000);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(calls()).as(out).isBetween(2, 4);
        assertThat(out).contains("durée illisible : prochain dans 2 s");
    }

    @Test
    @DisplayName("renew : ticket déjà dans son dernier tiers à chaque kinit → au plus un kinit par 15 s (ici 2 s), jamais une rafale")
    void renewNeverLoopsOnAnAlmostExpiredTicket() throws Exception {
        assertThat(init(Map.of("FAKE_PAST", "100", "FAKE_LIFE", "101")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        // Chaque ticket a commencé il y a 100 s et finit dans 1 s : son dernier tiers est TOUJOURS atteint.
        Process p = builder(this.renewEnv, Map.of("FAKE_PAST", "100", "FAKE_LIFE", "101", "GRAAL_KRB5_RENEW_RETRY_MIN", "2")).start();
        TimeUnit.MILLISECONDS.sleep(5_000);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(calls()).as(Files.readString(this.dir.resolve("out.log"))).isBetween(2, 4);
    }

    @Test
    @DisplayName("init : SIGTERM pendant les essais (échéance du Job) → keytab effacée, sortie 143")
    void initErasesTheKeytabOnSigterm() throws Exception {
        Process p = builder(this.initEnv, Map.of("FAKE_ERROR", "kinit: Cannot contact any KDC for realm 'ACME.GRAAL' while getting initial credentials",
                "GRAAL_KRB5_RETRY_SECONDS", "30")).start();
        TimeUnit.MILLISECONDS.sleep(2_000);
        assertThat(this.keytab.resolve("run.keytab")).exists();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isEqualTo(143);
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    @Test
    @DisplayName("renew : SIGTERM pendant un kinit qui ne répond pas → arrêt immédiat, kinit tué, keytab effacée")
    void sigtermStopsTheSidecarDuringAKinit() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "3")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "3", "FAKE_KINIT_SLEEP", "60")).start();
        TimeUnit.MILLISECONDS.sleep(4_000); // renouvellement à 2 s : le faux kinit dort 60 s
        assertThat(calls()).isEqualTo(1);
        long before = System.nanoTime();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat((System.nanoTime() - before) / 1_000_000).as("sans attendre la fin du kinit").isLessThan(3_000);
        assertThat(p.exitValue()).isZero();
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    @Test
    @DisplayName("RunEventWatcher : la raison d'un pod de run — kinit sorti en échec, sinon le dernier message du sidecar")
    void theWatcherReadsTheNamedReason() {
        Pod kinitFailed = pod("2026-11-22T10:00:00Z", status("kinit", 3, "KERBEROS_KEY_MISMATCH: kinit: Preauthentication failed while getting initial credentials"),
                status("krb5-renew", null, null));
        assertThat(KerberosRunFailures.of(List.of(kinitFailed))).hasValueSatisfying(f -> {
            assertThat(f.code()).isEqualTo("KERBEROS_KEY_MISMATCH");
            assertThat(f.eventMessage()).isEqualTo("Kerberos ticket not obtained (KERBEROS_KEY_MISMATCH): the key of the keytab is not the KDC's "
                    + "(wrong password or kvno: was the key rotated?) — kinit: Preauthentication failed while getting initial credentials");
        });
        Pod renewFailed = pod("2026-11-22T11:00:00Z", status("kinit", 0, ""),
                status("krb5-renew", 0, "KERBEROS_KDC_UNREACHABLE: 4 failed attempt(s), the ticket is valid until 2026-11-22T11:03:00Z: kinit: Cannot contact any KDC"));
        assertThat(KerberosRunFailures.of(List.of(kinitFailed, renewFailed))).as("le pod le plus récent d'abord")
                .hasValueSatisfying(f -> assertThat(f.container()).isEqualTo("krb5-renew"));
        // Le run a fini AVANT l'échéance du ticket : il a échoué pour autre chose, le renouvellement n'est pas la cause.
        Pod endedEarlier = new PodBuilder(renewFailed).editStatus().withContainerStatuses(new ContainerStatusBuilder().withName("key-driver")
                .withState(new ContainerStateBuilder().withNewTerminated().withExitCode(1).withFinishedAt("2026-11-22T11:01:00Z").endTerminated().build())
                .build()).endStatus().build();
        assertThat(KerberosRunFailures.of(List.of(endedEarlier))).isEmpty();
        Pod endedAfter = new PodBuilder(renewFailed).editStatus().withContainerStatuses(new ContainerStatusBuilder().withName("key-driver")
                .withState(new ContainerStateBuilder().withNewTerminated().withExitCode(1).withFinishedAt("2026-11-22T11:05:00Z").endTerminated().build())
                .build()).endStatus().build();
        assertThat(KerberosRunFailures.of(List.of(endedAfter))).hasValueSatisfying(f -> assertThat(f.code()).isEqualTo("KERBEROS_KDC_UNREACHABLE"));
        Pod healthy = pod("2026-11-22T12:00:00Z", status("kinit", 0, ""), status("krb5-renew", 0, ""));
        assertThat(KerberosRunFailures.of(List.of(healthy))).isEmpty();
        assertThat(KerberosRunFailures.of(List.of(pod("2026-11-22T12:00:00Z", status("kinit", 1, "Error")))))
                .hasValueSatisfying(f -> assertThat(f.code()).isEqualTo("KERBEROS_KINIT_FAILED"));
        assertThat(KerberosRunFailures.parse("KERBEROS_INVENTE: x", "kinit")).isEmpty();
        assertThat(KerberosRunFailures.parse("KERBEROS_CLOCK_SKEW: a\nb", "kinit")).hasValueSatisfying(f -> assertThat(f.detail()).isEqualTo("a b"));
    }

    private static io.fabric8.kubernetes.api.model.ContainerStatus status(String name, Integer exit, String message) {
        ContainerStatusBuilder b = new ContainerStatusBuilder().withName(name);
        if (exit != null) {
            b.withState(new ContainerStateBuilder().withNewTerminated().withExitCode(exit).withMessage(message).endTerminated().build());
        }
        return b.build();
    }

    private static Pod pod(String created, io.fabric8.kubernetes.api.model.ContainerStatus... statuses) {
        return new PodBuilder().withNewMetadata().withCreationTimestamp(created).endMetadata()
                .withNewStatus().withInitContainerStatuses(statuses).endStatus().build();
    }

    private static Set<PosixFilePermission> perms(String s) {
        return PosixFilePermissions.fromString(s);
    }

    // --- ADR 0114, lot K2 (PR 3) : une identité `password` ---------------------------------------------------------------

    @Test
    @DisplayName("password : le mot de passe 0400 dans le volume de la keytab, donné à kinit sur son ENTRÉE, jamais au journal ni en argument")
    void passwordOpensTheTicket() throws Exception {
        Path seen = this.dir.resolve("seen");
        Run r = run(this.passwordInitEnv, Map.of("FAKE_PASSWORD", PASSWORD, "FAKE_SEEN", seen.toString()));
        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(Files.readString(seen)).isEqualTo(PASSWORD);
        Path file = this.keytab.resolve("run.password");
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(perms("r--------"));
        assertThat(Files.readString(file)).isEqualTo(PASSWORD);
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
        assertThat(Files.getPosixFilePermissions(this.krb5.resolve("ccache"))).isEqualTo(perms("rw-r-----"));
        assertThat(r.out()).contains("ticket du run ouvert pour run/projet@ACME.GRAAL").doesNotContain(PASSWORD, PASSWORD_B64, "S3cr3t");
        assertThat(termination()).isEmpty();
        // Le modèle rendu : GRAAL_KRB5_PASSWORD dans kinit, jamais GRAAL_KRB5_KEYTAB ; rien pour le sidecar.
        assertThat(this.passwordInitEnv).containsKey("GRAAL_KRB5_PASSWORD").doesNotContainKey("GRAAL_KRB5_KEYTAB");
        assertThat(this.passwordRenewEnv).doesNotContainKeys("GRAAL_KRB5_PASSWORD", "GRAAL_KRB5_KEYTAB");
    }

    @Test
    @DisplayName("password faux : KERBEROS_KEY_MISMATCH DÉFINITIF au premier essai (sortie 3, UN seul kinit), mot de passe effacé — un AD verrouille le compte")
    void wrongPasswordIsNeverRetried() throws Exception {
        Run r = run(this.passwordInitEnv, Map.of("FAKE_PASSWORD", "un autre", "GRAAL_KRB5_TRIES", "10"));
        assertThat(r.exit()).as(r.out()).isEqualTo(3);
        assertThat(calls()).as("une seule demande au KDC").isEqualTo(1);
        assertThat(termination()).isEqualTo("KERBEROS_KEY_MISMATCH: kinit: Password incorrect while getting initial credentials");
        assertThat(this.keytab.resolve("run.password")).doesNotExist();
        assertThat(r.out()).doesNotContain(PASSWORD, PASSWORD_B64);
    }

    @Test
    @DisplayName("password illisible (pas du base64) : KERBEROS_PASSWORD_INVALID, sortie 3, aucun kinit")
    void unreadablePasswordIsNamed() throws Exception {
        Map<String, String> bad = new LinkedHashMap<>(this.passwordInitEnv);
        bad.put("GRAAL_KRB5_PASSWORD", "pas du base64 !");
        Run r = run(bad, Map.of());
        assertThat(r.exit()).isEqualTo(3);
        assertThat(calls()).isZero();
        assertThat(termination()).isEqualTo("KERBEROS_PASSWORD_INVALID: unreadable password (base64 of the run Secret)");
        assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.KINIT)).hasValueSatisfying(f ->
                assertThat(f.eventMessage()).startsWith("Kerberos ticket not obtained (KERBEROS_PASSWORD_INVALID): the password of the Kerberos identity"));
    }

    // --- ADR 0114, lot K3 : la keytab (ou les jetons) d'un Secret du cluster du client, montée par le kubelet -------------

    /** L'environnement de kinit pour une identité cluster-secret : GRAAL_KRB5_KEYTAB_SOURCE, jamais GRAAL_KRB5_KEYTAB. */
    private Map<String, String> clusterSecretEnv(Path source) {
        Map<String, String> env = new LinkedHashMap<>(this.initEnv);
        env.remove("GRAAL_KRB5_KEYTAB");
        env.put("GRAAL_KRB5_KEYTAB_SOURCE", source.toString());
        return env;
    }

    @Test
    @DisplayName("cluster-secret : la keytab du volume (lecture seule) recopiée 0400 dans SON volume, kinit -k -t ; jamais au journal")
    void clusterKeytabIsCopiedThenUsed() throws Exception {
        Path source = Files.createDirectories(this.dir.resolve("krb5-keytab-source")).resolve("keytab");
        Files.writeString(source, "keytab-du-client", StandardCharsets.US_ASCII);
        Files.setPosixFilePermissions(source, perms("r--r-----"));
        Run r = run(clusterSecretEnv(source), Map.of());
        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(calls()).isEqualTo(1);
        assertThat(Files.readString(this.keytab.resolve("run.keytab"))).isEqualTo("keytab-du-client");
        assertThat(Files.getPosixFilePermissions(this.keytab.resolve("run.keytab"))).isEqualTo(perms("r--------"));
        assertThat(Files.readString(source)).as("la source n'est pas touchée").isEqualTo("keytab-du-client");
        assertThat(r.out()).contains("ticket du run ouvert pour run/projet@ACME.GRAAL").doesNotContain("keytab-du-client");
        assertThat(termination()).isEmpty();
    }

    @Test
    @DisplayName("cluster-secret : Secret ou clé absents (volume optional vide) → KERBEROS_KEYTAB_SECRET_NOT_FOUND, sortie 3, AUCUN kinit")
    void anAbsentClusterSecretIsNamed() throws Exception {
        Path absent = this.dir.resolve("krb5-keytab-source").resolve("keytab");
        Run r = run(clusterSecretEnv(absent), Map.of("GRAAL_KRB5_TRIES", "10"));
        assertThat(r.exit()).as(r.out()).isEqualTo(3);
        assertThat(calls()).as("aucune demande au KDC").isZero();
        assertThat(termination()).isEqualTo("KERBEROS_KEYTAB_SECRET_NOT_FOUND: no keytab in the Secret of the namespace of the infrastructure (Secret or key absent)");
        assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.KINIT)).hasValueSatisfying(f ->
                assertThat(f.eventMessage()).startsWith("Kerberos ticket not obtained (KERBEROS_KEYTAB_SECRET_NOT_FOUND): the Secret of the Kerberos identity"));
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    /** Le script de l'init-container hadoop-tokens, extrait du Job rendu pour des jetons de délégation (lot K3b). */
    @SuppressWarnings("unchecked")
    private Run tokens(Path source, Path out) throws Exception {
        Map<String, Object> root = GoldenTemplatesTest.clusterSecret(TemplateComplianceTest.model(bash()), true);
        String rendered = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("job.yaml.ftl", TemplateTypes.withJobType(root));
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("spec")).get("template")).get("spec");
        List<String> command = (List<String>) ((List<Map<String, Object>>) pod.get("initContainers")).stream()
                .filter(c -> "hadoop-tokens".equals(c.get("name"))).findFirst().orElseThrow().get("command");
        Path script = this.dir.resolve("hadoop-tokens.sh");
        Files.writeString(script, command.get(2), StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder(SH.toString(), script.toString()).directory(this.dir.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                .redirectOutput(this.dir.resolve("out.log").toFile()).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        env.put("LANG", "C");
        env.put("GRAAL_KRB5_PRINCIPAL", "svc-graal@AD.ACME.FR");
        env.put("GRAAL_HADOOP_TOKENS_SOURCE", source.toString());
        env.put("GRAAL_HADOOP_TOKENS_DIR", out.toString());
        env.put("GRAAL_KRB5_CONF", KerberosConnections.realmOnly("AD.ACME.FR"));
        env.put("GRAAL_KRB5_TERMINATION", this.termination.toString());
        Process p = pb.start();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), Files.readString(this.dir.resolve("out.log")));
    }

    private static BashOptions bash() {
        BashOptions bash = new BashOptions();
        bash.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        bash.setLines(List.of("true"));
        bash.setInstanceType("Standard_General_G4_v1");
        return bash;
    }

    @Test
    @DisplayName("jetons (K3b) : un fichier de jetons Hadoop (HDTS) recopié 0440 pour le run ; absent → NOT_FOUND ; autre chose (jeton de compte de service) → INVALID, rien recopié")
    void delegationTokensAreCheckedThenCopied() throws Exception {
        Path sourceDir = Files.createDirectories(this.dir.resolve("hadoop-tokens-source"));
        Path out = Files.createDirectories(this.dir.resolve("hadoop-tokens"));
        Path source = sourceDir.resolve("tokens");
        byte[] hdts = new byte[]{'H', 'D', 'T', 'S', 1, 0, 0, 0, 7};
        Files.write(source, hdts);
        Run ok = tokens(source, out);
        assertThat(ok.exit()).as(ok.out()).isZero();
        assertThat(Files.readAllBytes(out.resolve("tokens"))).isEqualTo(hdts);
        assertThat(Files.getPosixFilePermissions(out.resolve("tokens"))).isEqualTo(perms("r--r-----"));
        assertThat(Files.readString(out.resolve("krb5.conf"))).contains("default_realm = AD.ACME.FR").doesNotContain("[realms]").doesNotContainPattern("(?m)^\\s*kdc\\s*=");
        assertThat(Files.getPosixFilePermissions(out.resolve("krb5.conf"))).isEqualTo(perms("r--r--r--"));
        assertThat(ok.out()).contains("9 octets").contains("svc-graal@AD.ACME.FR");
        // Revue sécurité de #954, mineur 4 : le principal d'une identité à jetons est DÉCLARÉ, jamais vérifié — le journal le dit.
        assertThat(ok.out()).contains("principal DÉCLARÉ svc-graal@AD.ACME.FR, non vérifié");
        assertThat(termination()).isEmpty();

        Files.delete(out.resolve("tokens"));
        Files.writeString(source, "eyJhbGciOiJSUzI1NiJ9.jeton-de-compte-de-service", StandardCharsets.US_ASCII);
        Run invalid = tokens(source, out);
        assertThat(invalid.exit()).isEqualTo(3);
        assertThat(out.resolve("tokens")).as("rien n'atteint le code de l'utilisateur").doesNotExist();
        assertThat(termination()).startsWith("KERBEROS_DELEGATION_TOKEN_INVALID: ");
        assertThat(invalid.out()).doesNotContain("eyJhbGci");

        Files.delete(source);
        Run absent = tokens(source, out);
        assertThat(absent.exit()).isEqualTo(3);
        assertThat(termination()).startsWith("KERBEROS_DELEGATION_TOKEN_NOT_FOUND: ");
        assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.TOKENS)).hasValueSatisfying(f ->
                assertThat(f.eventMessage()).startsWith("Hadoop delegation tokens not mounted (KERBEROS_DELEGATION_TOKEN_NOT_FOUND)"));
        Pod failed = pod("2026-11-25T12:00:00Z", status("hadoop-tokens", 3, termination()));
        assertThat(KerberosRunFailures.of(List.of(failed))).hasValueSatisfying(f -> {
            assertThat(f.code()).isEqualTo("KERBEROS_DELEGATION_TOKEN_NOT_FOUND");
            assertThat(f.container()).isEqualTo("hadoop-tokens");
        });
    }

    @Test
    @DisplayName("password : le sidecar renouvelle depuis le fichier (entrée de kinit) ; SIGTERM → sortie 0, mot de passe effacé")
    void passwordRenewsAndIsErasedOnSigterm() throws Exception {
        assertThat(run(this.passwordInitEnv, Map.of("FAKE_PASSWORD", PASSWORD, "FAKE_LIFE", "6")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.passwordRenewEnv, Map.of("FAKE_PASSWORD", PASSWORD, "FAKE_LIFE", "6", "GRAAL_KRB5_RENEW_RETRY_MIN", "1")).start();
        TimeUnit.MILLISECONDS.sleep(9_500);
        assertThat(this.keytab.resolve("run.password")).exists();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(calls()).as(out).isBetween(2, 3);
        assertThat(out).contains("ticket renouvelé pour run/projet@ACME.GRAAL").doesNotContain(PASSWORD, PASSWORD_B64);
        assertThat(this.keytab.resolve("run.password")).doesNotExist();
    }

    @Test
    @DisplayName("password changé dans l'AD pendant le run : le sidecar n'essaie qu'UNE fois (KEY_MISMATCH définitif), efface le mot de passe")
    void passwordRenewNeverRetriesAMismatch() throws Exception {
        assertThat(run(this.passwordInitEnv, Map.of("FAKE_PASSWORD", PASSWORD, "FAKE_LIFE", "3")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.passwordRenewEnv, Map.of("FAKE_PASSWORD", "changé dans l'AD", "FAKE_LIFE", "3",
                "GRAAL_KRB5_RENEW_RETRY_MIN", "1", "GRAAL_KRB5_RENEW_RETRY_MAX", "2")).start();
        TimeUnit.MILLISECONDS.sleep(7_500);
        String message = termination();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(calls()).isEqualTo(1);
        assertThat(message).startsWith("KERBEROS_KEY_MISMATCH: 1 failed attempt(s)");
        assertThat(this.keytab.resolve("run.password")).doesNotExist();
    }

    @Test
    @DisplayName("password : SIGTERM pendant les essais de kinit (KDC injoignable) → mot de passe effacé, sortie 143")
    void passwordErasedOnSigtermDuringInit() throws Exception {
        Process p = builder(this.passwordInitEnv, Map.of("FAKE_PASSWORD", PASSWORD, "FAKE_FAIL_AFTER", "0",
                "GRAAL_KRB5_RETRY_SECONDS", "30")).start();
        TimeUnit.MILLISECONDS.sleep(2_000);
        assertThat(this.keytab.resolve("run.password")).exists();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isEqualTo(143);
        assertThat(this.keytab.resolve("run.password")).doesNotExist();
    }

    private Run run(Map<String, String> podEnv, Map<String, String> extra) throws Exception {
        Process p = builder(podEnv, extra).start();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).as("kinit se termine").isTrue();
        return new Run(p.exitValue(), Files.readString(this.dir.resolve("out.log")));
    }

    // --- le VRAI binaire MIT (toolbox 89ed1ab7) contre le VRAI KDC (image du KDC géré) -------------------------------------

    static final String TOOLBOX = System.getProperty("graal.test.toolbox.image",
            "registry.example.com/graal-runtime/toolbox:89ed1ab7d4eba34cbf7b100630f31bb0145d72c1");

    /**
     * Risque §8 du plan K2/K3, mesuré : {@code kinit} de MIT 1.21.3 (Alpine, toolbox de la plateforme) lit le mot de passe
     * sur son ENTRÉE quand elle n'est pas un terminal (une ligne, fin de ligne facultative) et écrit l'invite sur sa sortie.
     * Le script RENDU, joué dans la toolbox (UID 10002, rootfs en lecture seule, sans capacité) contre l'image du KDC géré
     * (principal au mot de passe dérivé de la clé racine, préauthentification exigée, comme un AD) : bon mot de passe → TGT,
     * fichier 0400 ; faux → KERBEROS_KEY_MISMATCH, sortie 3, et UNE SEULE préauthentification refusée au journal du KDC ;
     * le sidecar renouvelle depuis le fichier ; SIGTERM l'efface. Docker ou une image absents : SAUTÉ, et dit.
     */
    @Test
    @DisplayName("vrai MIT 1.21.3 : kinit lit le mot de passe sur stdin ; faux → KEY_MISMATCH, UNE préauth refusée au KDC ; renouvelé ; effacé au SIGTERM")
    void realMitKinitReadsThePasswordOnStdin() throws Exception {
        assumeTrue(graal.systems.system.KdcKeysTest.dockerHasImage(graal.systems.system.KdcKeysTest.IMAGE),
                "Docker ou l'image du KDC absente (" + graal.systems.system.KdcKeysTest.IMAGE + ")");
        assumeTrue(graal.systems.system.KdcKeysTest.dockerHasImage(TOOLBOX), "image toolbox absente (" + TOOLBOX + ")");
        String realm = "K2X.GRAAL.TEST";
        String root = graal.systems.system.KdcKeysTest.randomRoot();
        String password = graal.systems.system.KdcKeys.password(root, realm, "svc", 1);
        Path work = Files.createDirectories(this.dir.resolve("work"));
        Path rootFile = work.resolve("root");
        Files.writeString(rootFile, root + "\n");
        Files.writeString(work.resolve("kerberos-ticket.sh"), this.passwordCommand.get(2));
        for (String sub : List.of("krb5", "kt", "term")) {
            Files.createDirectories(work.resolve(sub));
            Files.setPosixFilePermissions(work.resolve(sub), PosixFilePermissions.fromString("rwxrwxrwx"));
        }
        Files.setPosixFilePermissions(this.dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwxr-xr-x"));
        for (String f : List.of("root", "kerberos-ticket.sh")) {
            Files.setPosixFilePermissions(work.resolve(f), PosixFilePermissions.fromString("rw-r--r--"));
        }
        String kdc = "graal-k2x-kdc-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        String renew = kdc + "-renew";
        String conf = Krb5Conf.of(realm, List.of("127.0.0.1:8888")).withTicketLifetime(java.time.Duration.ofSeconds(60)).render();
        try {
            graal.systems.system.KdcKeysTest.Result started = graal.systems.system.KdcKeysTest.docker(List.of("run", "-d", "--name", kdc, "--read-only",
                    "--cap-drop=ALL", "--security-opt=no-new-privileges", "--tmpfs", "/var/lib/graal-kdc:rw,mode=1777", "--tmpfs", "/tmp:rw,mode=1777",
                    "-v", rootFile + ":/etc/graal-kdc/root:ro", "-e", "GRAAL_KDC_REALM=" + realm, "-e", "GRAAL_KDC_PRINCIPALS=svc:1",
                    graal.systems.system.KdcKeysTest.IMAGE));
            assertThat(started.exit()).as(started.output()).isZero();
            boolean up = false;
            for (int i = 0; i < 60 && !up; i++) {
                up = graal.systems.system.KdcKeysTest.docker(List.of("logs", kdc)).output().contains("commencing operation");
                if (!up) {
                    Thread.sleep(500);
                }
            }
            assertThat(up).isTrue();
            java.util.function.Function<String, List<String>> client = (pw) -> List.of("run", "--rm", "--network", "container:" + kdc,
                    "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user", "10002:10001", "-v", work + ":/w",
                    "--entrypoint", "/bin/sh", "-e", "GRAAL_KRB5_MODE=init", "-e", "GRAAL_KRB5_PRINCIPAL=svc@" + realm, "-e", "GRAAL_KRB5_CONF=" + conf,
                    "-e", "GRAAL_KRB5_PASSWORD=" + Base64.getEncoder().encodeToString(pw.getBytes(StandardCharsets.UTF_8)),
                    "-e", "GRAAL_KRB5_DIR=/w/krb5", "-e", "GRAAL_KRB5_KEYTAB_DIR=/w/kt", "-e", "GRAAL_KRB5_TERMINATION=/w/term/log",
                    "-e", "GRAAL_KRB5_TRIES=3", TOOLBOX, "/w/kerberos-ticket.sh");

            // Faux d'abord : une seule préauthentification refusée, raison nommée, rien d'écrit.
            graal.systems.system.KdcKeysTest.Result wrong = graal.systems.system.KdcKeysTest.docker(client.apply("pas-le-bon"));
            assertThat(wrong.exit()).as(wrong.output()).isEqualTo(3);
            // Le message de fin est 0600 à l'UID 10002 (umask 077 du script) : relu par ce même UID.
            assertThat(asPlatformUid(work, "/w/term/log")).isEqualTo("KERBEROS_KEY_MISMATCH: kinit: Password incorrect while getting initial credentials");
            assertThat(work.resolve("kt/run.password")).doesNotExist();
            String log = graal.systems.system.KdcKeysTest.docker(List.of("logs", kdc)).output();
            assertThat(log.lines().filter(l -> l.contains("PREAUTH_FAILED") && l.contains("svc@" + realm)).count())
                    .as("UNE demande au mauvais mot de passe au KDC\n" + log).isEqualTo(1);

            // Bon : un TGT, le fichier 0400 du seul UID 10002, rien au journal.
            graal.systems.system.KdcKeysTest.Result good = graal.systems.system.KdcKeysTest.docker(client.apply(password));
            assertThat(good.exit()).as(good.output()).isZero();
            assertThat(good.output()).contains("ticket du run ouvert pour svc@" + realm).doesNotContain(password);
            assertThat(Files.getPosixFilePermissions(work.resolve("kt/run.password"))).isEqualTo(perms("r--------"));
            assertThat(log(kdc)).contains("ISSUE").contains("svc@" + realm + " for krbtgt/" + realm + "@" + realm);

            // Le sidecar : renouvelle depuis le fichier (marge de 58 s sur un ticket de 60 s : toutes les ~2 s), SIGTERM → 0, effacé.
            graal.systems.system.KdcKeysTest.Result sidecar = graal.systems.system.KdcKeysTest.docker(List.of("run", "-d", "--name", renew,
                    "--network", "container:" + kdc, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user", "10002:10001",
                    "-v", work + ":/w", "--entrypoint", "/bin/sh", "-e", "GRAAL_KRB5_MODE=renew", "-e", "GRAAL_KRB5_PRINCIPAL=svc@" + realm,
                    "-e", "GRAAL_KRB5_DIR=/w/krb5", "-e", "GRAAL_KRB5_KEYTAB_DIR=/w/kt", "-e", "GRAAL_KRB5_TERMINATION=/w/term/renew",
                    "-e", "GRAAL_KRB5_RENEW_MARGIN=58", "-e", "GRAAL_KRB5_RENEW_RETRY_MIN=1", TOOLBOX, "/w/kerberos-ticket.sh"));
            assertThat(sidecar.exit()).as(sidecar.output()).isZero();
            long before = issued(kdc, realm);
            Thread.sleep(8_000);
            assertThat(issued(kdc, realm) - before).as("TGT renouvelés depuis le mot de passe en 8 s").isGreaterThanOrEqualTo(2);
            graal.systems.system.KdcKeysTest.Result stopped = graal.systems.system.KdcKeysTest.docker(List.of("stop", "-t", "10", renew));
            assertThat(stopped.exit()).as(stopped.output()).isZero();
            graal.systems.system.KdcKeysTest.Result exit = graal.systems.system.KdcKeysTest.docker(List.of("inspect", "--format", "{{.State.ExitCode}}", renew));
            assertThat(exit.output().strip()).isEqualTo("0");
            assertThat(work.resolve("kt/run.password")).doesNotExist();
            assertThat(graal.systems.system.KdcKeysTest.docker(List.of("logs", renew)).output()).doesNotContain(password);
        } finally {
            graal.systems.system.KdcKeysTest.docker(List.of("rm", "-f", renew));
            graal.systems.system.KdcKeysTest.docker(List.of("rm", "-f", kdc));
        }
    }

    private static String asPlatformUid(Path work, String file) throws Exception {
        return graal.systems.system.KdcKeysTest.docker(List.of("run", "--rm", "--user", "10002:10001", "-v", work + ":/w",
                "--entrypoint", "cat", TOOLBOX, file)).output();
    }

    private static String log(String container) throws Exception {
        return graal.systems.system.KdcKeysTest.docker(List.of("logs", container)).output();
    }

    private static long issued(String kdc, String realm) throws Exception {
        return log(kdc).lines().filter(l -> l.contains("ISSUE") && l.contains("svc@" + realm + " for krbtgt/")).count();
    }
}
