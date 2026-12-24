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
 * ADR 0114, lot K1: the script of the run's two Kerberos containers ({@code kerberos-ticket.sh}), EXTRACTED from the
 * Job rendered by {@code job.yaml.ftl}, run by {@code /bin/sh} with the environment the pod would receive (the
 * {@code secretKeyRef} replaced by the keytab) and FAKE {@code kinit}/{@code klist} first in the {@code PATH}: the fake
 * {@code kinit} writes a "cache" carrying its start and end times (lifetime {@code FAKE_LIFE}), or fails with the
 * MIT 1.21.3 message recorded on 2026-11-22 ({@code FAKE_ERROR}); the fake {@code klist} prints the TGT line like MIT.
 * The real MIT (busybox, {@code date -D}) is exercised on k3d by {@code ManagedKdcK3dLiveTest}.
 *
 * <p>EMPTIED environment, input on /dev/null, output to a file: in CI (eclipse-temurin), a script inheriting the
 * JVM's environment waited until the timeout (memory of the KDC test bench, #732).</p>
 */
class KerberosTicketScriptTest {

    private static final Path SH = Path.of("/bin/sh");
    private static final String KEYTAB = Base64.getEncoder().encodeToString("test-keytab".getBytes(StandardCharsets.US_ASCII));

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
    /** ADR 0114, lot K2 (PR 3): the same Job rendered for a `password` identity. */
    private List<String> passwordCommand;
    private Map<String, String> passwordInitEnv;
    private Map<String, String> passwordRenewEnv;
    /** The password (spaces, dollar, quote: the script leaves them alone) and its base64, the value of GRAAL_KRB5_PASSWORD. */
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
        // The fake kinit: `-c FILE:<cache>` received, a call noted, then the "start end" cache or the failure message.
        fake("kinit", """
                #!/bin/sh
                echo call >> "$FAKE_CALLS"
                [ -z "${FAKE_KINIT_SLEEP:-}" ] || sleep "$FAKE_KINIT_SLEEP"
                cache=""
                usekt=0
                while [ "$#" -gt 0 ]; do case "$1" in -c) cache="${2#FILE:}"; shift 2 ;; -k) usekt=1; shift ;; --) shift; break ;; *) shift ;; esac; done
                # `password` identity (lot K2): the password arrives on STDIN, one line, never as an argument.
                if [ "$usekt" = 0 ]; then
                  IFS= read -r pw || [ -n "$pw" ] || { echo "kinit: Pre-authentication failed: Cannot read password while getting initial credentials" >&2; exit 1; }
                  [ -z "${FAKE_SEEN:-}" ] || printf '%s' "$pw" > "$FAKE_SEEN"
                  [ "$pw" = "${FAKE_PASSWORD:-}" ] || { echo "kinit: Password incorrect while getting initial credentials" >&2; exit 1; }
                fi
                if [ -n "${FAKE_FAIL_AFTER:-}" ] && [ "$(wc -l < "$FAKE_CALLS")" -gt "$FAKE_FAIL_AFTER" ]; then FAKE_ERROR="${FAKE_ERROR:-kinit: Cannot contact any KDC for realm 'ACME.GRAAL' while getting initial credentials}"; fi
                if [ -n "${FAKE_ERROR:-}" ]; then echo "$FAKE_ERROR" >&2; exit 1; fi
                [ "$1" = "run/project@ACME.GRAAL" ] || { echo "kinit: wrong principal $1" >&2; exit 1; }
                now=$(($(date +%s) - ${FAKE_PAST:-0})); echo "$now $((now + ${FAKE_LIFE:-36000}))" > "$cache"
                """);
        fake("klist", """
                #!/bin/sh
                [ -z "${FAKE_KLIST_FAIL:-}" ] || { echo "klist: format unknown" >&2; exit 1; }
                cache=""
                while [ "$#" -gt 0 ]; do case "$1" in -c) cache="${2#FILE:}"; shift 2 ;; *) shift ;; esac; done
                [ -s "$cache" ] || { echo "klist: No credentials cache found" >&2; exit 1; }
                read s e < "$cache"
                echo "Ticket cache: FILE:$cache"
                echo "Default principal: run/project@ACME.GRAAL"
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

    /** The init containers of the Job rendered by job.yaml.ftl, for a keytab or (lot K2) a password. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> inits(boolean password) {
        BashOptions bash = new BashOptions();
        bash.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        bash.setLines(List.of("true"));
        bash.setInstanceType("Standard_General_G4_v1");
        Map<String, Object> root = TemplateComplianceTest.model(bash);
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> kerberos = new LinkedHashMap<>();
        kerberos.put("principal", "run/project@ACME.GRAAL");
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
        // The script is the SAME for a keytab and a password (included as is): only the environment changes.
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
        // The 240 s margin before expiry would win over the remaining third of these tests' few-second tickets:
        // cut here, measured by renewKeepsAMarginBeforeExpiry.
        env.put("GRAAL_KRB5_RENEW_MARGIN", "0");
        env.put("FAKE_CALLS", this.calls.toString());
        env.putAll(extra);
        // "<unset>": the variable is not set (the script's default applies).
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
    @DisplayName("init: krb5.conf 0444, keytab 0400 in ITS volume, cache 0640 renamed; no reason written")
    void initOpensTheTicket() throws Exception {
        Run r = init(Map.of());
        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(r.out()).contains("run ticket opened for run/project@ACME.GRAAL (valid until 20");
        assertThat(Files.readString(this.krb5.resolve("krb5.conf"))).contains("default_realm = ACME.GRAAL", "permitted_enctypes = " + Krb5Conf.AES);
        assertThat(Files.getPosixFilePermissions(this.krb5.resolve("krb5.conf"))).isEqualTo(perms("r--r--r--"));
        assertThat(Files.getPosixFilePermissions(this.krb5.resolve("ccache"))).isEqualTo(perms("rw-r-----"));
        assertThat(Files.getPosixFilePermissions(this.keytab.resolve("run.keytab"))).isEqualTo(perms("r--------"));
        assertThat(Files.readString(this.keytab.resolve("run.keytab"))).isEqualTo("test-keytab");
        assertThat(this.krb5.resolve(".ccache.new")).doesNotExist();
        assertThat(termination()).isEmpty();
        assertThat(r.out()).doesNotContain(KEYTAB, "test-keytab");
    }

    @Test
    @DisplayName("init: each MIT failure has its named reason, exit 3 (the Job fails at once), keytab erased")
    void initNamesTheFailure() throws Exception {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("kinit: Client 'run/project@ACME.GRAAL' not found in Kerberos database while getting initial credentials", "KERBEROS_PRINCIPAL_UNKNOWN");
        cases.put("kinit: Preauthentication failed while getting initial credentials", "KERBEROS_KEY_MISMATCH");
        cases.put("kinit: Clock skew too great while getting initial credentials", "KERBEROS_CLOCK_SKEW");
        cases.put("kinit: KDC has no support for encryption type while getting initial credentials", "KERBEROS_ENCTYPE_REFUSED");
        cases.put("kinit: Keytab contains no suitable keys for run/project@ACME.GRAAL while getting initial credentials", "KERBEROS_KEYTAB_NO_KEY");
        cases.put("kinit: Pre-authentication failed: No key table entry found for run/project@ACME.GRAAL while getting initial credentials", "KERBEROS_KEYTAB_NO_KEY");
        cases.put("kinit: Pre-authentication failed: Unsupported key table format version number while getting initial credentials", "KERBEROS_KEYTAB_INVALID");
        cases.put("kinit: Cannot find KDC for realm \"ACME.GRAAL\" while getting initial credentials", "KERBEROS_REALM_UNKNOWN");
        cases.put("kinit: Client's credentials have been revoked while getting initial credentials", "KERBEROS_PRINCIPAL_DISABLED");
        cases.put("kinit: something else", "KERBEROS_KINIT_FAILED");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            Files.deleteIfExists(this.calls);
            Files.deleteIfExists(this.termination);
            Run r = init(Map.of("FAKE_ERROR", c.getKey(), "GRAAL_KRB5_TRIES", "2"));
            assertThat(r.exit()).as(c.getKey() + "\n" + r.out()).isEqualTo(3);
            assertThat(termination()).as(c.getKey()).isEqualTo(c.getValue() + ": " + c.getKey());
            assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.KINIT)).as(c.getKey())
                    .hasValueSatisfying(f -> assertThat(f.code()).isEqualTo(c.getValue()));
            assertThat(this.keytab.resolve("run.keytab")).as("keytab erased: " + c.getKey()).doesNotExist();
            // Unknown principal: retried (managed KDC mid-rollout); the rest: a single attempt.
            assertThat(calls()).as(c.getKey()).isEqualTo("KERBEROS_PRINCIPAL_UNKNOWN".equals(c.getValue()) ? 2 : 1);
        }
    }

    @Test
    @DisplayName("init: an unreachable KDC is retried then exits with 4 (the job's attempts apply); unreadable keytab: 3")
    void initRetriesAnUnreachableKdc() throws Exception {
        Run r = init(Map.of("FAKE_ERROR", "kinit: Cannot contact any KDC for realm 'ACME.GRAAL' while getting initial credentials",
                "GRAAL_KRB5_TRIES", "3"));
        assertThat(r.exit()).as(r.out()).isEqualTo(4);
        assertThat(calls()).isEqualTo(3);
        assertThat(r.out()).contains("KERBEROS_KDC_UNREACHABLE, retrying (1/3)", "retrying (2/3)");
        assertThat(termination()).startsWith("KERBEROS_KDC_UNREACHABLE: kinit: Cannot contact any KDC");

        Files.deleteIfExists(this.termination);
        Map<String, String> bad = new LinkedHashMap<>(this.initEnv);
        bad.put("GRAAL_KRB5_KEYTAB", "not base64!");
        Process p = builder(bad, Map.of()).start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isEqualTo(3);
        assertThat(termination()).isEqualTo("KERBEROS_KEYTAB_INVALID: unreadable keytab (base64 of the run Secret)");
    }

    @Test
    @DisplayName("renew: gets a new ticket when a third of its life remains, several times; SIGTERM → fast exit 0, keytab erased")
    void renewRenewsBeforeExpiryAndStopsOnSigterm() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "6")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "6", "GRAAL_KRB5_RENEW_RETRY_MIN", "1")).start();
        TimeUnit.MILLISECONDS.sleep(9_500);
        long before = System.nanoTime();
        p.destroy(); // SIGTERM: what the kubelet sends to the sidecars when the main container has finished
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).as("the sidecar stops on SIGTERM").isTrue();
        long stopMs = (System.nanoTime() - before) / 1_000_000;
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(stopMs).as("stop without waiting for the end of the sleep").isLessThan(3_000);
        // 6 s of lifetime, renewed at 4 s: at least two renewals in 9.5 s, and not one more than the lifetime requires.
        assertThat(calls()).as(out).isBetween(2, 3);
        assertThat(out).contains("ticket renewed for run/project@ACME.GRAAL, valid until", "end of run, keytab erased");
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
        assertThat(termination()).isEmpty();
    }

    /**
     * Lot K1, second part (test bench of 2026-11-23): Hadoop only rereads the cache once a minute; so the sidecar renews
     * at the latest GRAAL_KRB5_RENEW_MARGIN before expiry, even if the remaining third falls later. 6 s ticket,
     * 5 s margin: renewed after 1 s of life (bounded by the minimum of one second between two kinit), instead of 4 s.
     */
    @Test
    @DisplayName("renew: at the latest GRAAL_KRB5_RENEW_MARGIN before expiry, even before the remaining third")
    void renewKeepsAMarginBeforeExpiry() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "6")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "6", "GRAAL_KRB5_RENEW_RETRY_MIN", "1",
                "GRAAL_KRB5_RENEW_MARGIN", "5")).start();
        TimeUnit.MILLISECONDS.sleep(6_500);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        // At the remaining third: 1 or 2 renewals in 6.5 s; with the 5 s margin: about one per second.
        assertThat(calls()).as(out).isGreaterThanOrEqualTo(4);
    }

    /**
     * 2026-11-24: an Active Directory (Samba 4.20.6, measured) refuses any service ticket requested with a TGT 120 s or
     * less from its end, and Hadoop only rereads the cache once a minute: the DEFAULT margin is 240 s. 245 s ticket,
     * without GRAAL_KRB5_RENEW_MARGIN: renewed around 5 s of life (240 s margin) — at the remaining third (163 s), or
     * with the old 90 s margin (155 s), no renewal within the test's 9 s.
     */
    @Test
    @DisplayName("renew: by default, at the latest 240 s before expiry (an AD refuses a TGT 2 min from its end)")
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
        assertThat(out).contains("ticket renewed for run/project@ACME.GRAAL");
    }

    /**
     * Security counter-review of 2026-11-23, no. 1: a wrong key (account password changed in the AD during the run)
     * is not fixed by retrying; each new attempt would be one more "Preauthentication failed", in every pod,
     * and an AD locks the customer's account. The sidecar tries only ONCE, keeps the reason and erases the keytab.
     */
    @Test
    @DisplayName("renew: a permanent failure (wrong key) is never retried; reason held, keytab erased, SIGTERM → 0")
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
        assertThat(calls()).as("a single attempt in 7.5 s (without the rule: one every second or two) — " + out).isEqualTo(1);
        assertThat(message).startsWith("KERBEROS_KEY_MISMATCH: 1 failed attempt(s)");
        assertThat(out).contains("KERBEROS_KEY_MISMATCH is final, no more renewals");
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    @Test
    @DisplayName("renew: a failed renewal is retried and its named reason held in the final message; once recovered, erased")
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
        assertThat(calls()).as("retried (1 s, then 2 s)").isGreaterThanOrEqualTo(3);
        assertThat(KerberosRunFailures.parse(message, KerberosRunFailures.RENEW)).hasValueSatisfying(f -> assertThat(f.eventMessage())
                .startsWith("Kerberos ticket renewal failed (KERBEROS_KDC_UNREACHABLE): no KDC of the realm answered over TCP"));
        assertThat(out).contains("KERBEROS_KDC_UNREACHABLE, renewal failing (1)");
    }

    @Test
    @DisplayName("renew: unreadable ticket lifetime → one ticket, then one per fixed interval, never a burst at the KDC")
    void renewIsBoundedWhenTheLifetimeIsUnreadable() throws Exception {
        assertThat(init(Map.of()).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_KLIST_FAIL", "1", "GRAAL_KRB5_BLIND_RENEW_SECONDS", "2")).start();
        TimeUnit.MILLISECONDS.sleep(5_000);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String out = Files.readString(this.dir.resolve("out.log"));
        assertThat(calls()).as(out).isBetween(2, 4);
        assertThat(out).contains("lifetime unreadable: next one in 2 s");
    }

    @Test
    @DisplayName("renew: ticket already in its last third at each kinit → at most one kinit every 15 s (here 2 s), never a burst")
    void renewNeverLoopsOnAnAlmostExpiredTicket() throws Exception {
        assertThat(init(Map.of("FAKE_PAST", "100", "FAKE_LIFE", "101")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        // Each ticket started 100 s ago and ends in 1 s: its last third is ALWAYS reached.
        Process p = builder(this.renewEnv, Map.of("FAKE_PAST", "100", "FAKE_LIFE", "101", "GRAAL_KRB5_RENEW_RETRY_MIN", "2")).start();
        TimeUnit.MILLISECONDS.sleep(5_000);
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(calls()).as(Files.readString(this.dir.resolve("out.log"))).isBetween(2, 4);
    }

    @Test
    @DisplayName("init: SIGTERM during the attempts (Job deadline) → keytab erased, exit 143")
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
    @DisplayName("renew: SIGTERM during a kinit that does not answer → immediate stop, kinit killed, keytab erased")
    void sigtermStopsTheSidecarDuringAKinit() throws Exception {
        assertThat(init(Map.of("FAKE_LIFE", "3")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.renewEnv, Map.of("FAKE_LIFE", "3", "FAKE_KINIT_SLEEP", "60")).start();
        TimeUnit.MILLISECONDS.sleep(4_000); // renewal at 2 s: the fake kinit sleeps 60 s
        assertThat(calls()).isEqualTo(1);
        long before = System.nanoTime();
        p.destroy();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat((System.nanoTime() - before) / 1_000_000).as("without waiting for kinit to end").isLessThan(3_000);
        assertThat(p.exitValue()).isZero();
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    @Test
    @DisplayName("RunEventWatcher: the reason of a run pod — kinit exited with a failure, otherwise the last message of the sidecar")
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
        assertThat(KerberosRunFailures.of(List.of(kinitFailed, renewFailed))).as("the most recent pod first")
                .hasValueSatisfying(f -> assertThat(f.container()).isEqualTo("krb5-renew"));
        // The run finished BEFORE the ticket expired: it failed for something else, renewal is not the cause.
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

    // --- ADR 0114, lot K2 (PR 3): a `password` identity -----------------------------------------------------------------

    @Test
    @DisplayName("password: the password 0400 in the keytab volume, given to kinit on its STDIN, never in the log or as an argument")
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
        assertThat(r.out()).contains("run ticket opened for run/project@ACME.GRAAL").doesNotContain(PASSWORD, PASSWORD_B64, "S3cr3t");
        assertThat(termination()).isEmpty();
        // The rendered model: GRAAL_KRB5_PASSWORD in kinit, never GRAAL_KRB5_KEYTAB; nothing for the sidecar.
        assertThat(this.passwordInitEnv).containsKey("GRAAL_KRB5_PASSWORD").doesNotContainKey("GRAAL_KRB5_KEYTAB");
        assertThat(this.passwordRenewEnv).doesNotContainKeys("GRAAL_KRB5_PASSWORD", "GRAAL_KRB5_KEYTAB");
    }

    @Test
    @DisplayName("wrong password: PERMANENT KERBEROS_KEY_MISMATCH on the first attempt (exit 3, ONE kinit only), password erased — an AD locks the account")
    void wrongPasswordIsNeverRetried() throws Exception {
        Run r = run(this.passwordInitEnv, Map.of("FAKE_PASSWORD", "another one", "GRAAL_KRB5_TRIES", "10"));
        assertThat(r.exit()).as(r.out()).isEqualTo(3);
        assertThat(calls()).as("a single request to the KDC").isEqualTo(1);
        assertThat(termination()).isEqualTo("KERBEROS_KEY_MISMATCH: kinit: Password incorrect while getting initial credentials");
        assertThat(this.keytab.resolve("run.password")).doesNotExist();
        assertThat(r.out()).doesNotContain(PASSWORD, PASSWORD_B64);
    }

    @Test
    @DisplayName("unreadable password (not base64): KERBEROS_PASSWORD_INVALID, exit 3, no kinit")
    void unreadablePasswordIsNamed() throws Exception {
        Map<String, String> bad = new LinkedHashMap<>(this.passwordInitEnv);
        bad.put("GRAAL_KRB5_PASSWORD", "not base64!");
        Run r = run(bad, Map.of());
        assertThat(r.exit()).isEqualTo(3);
        assertThat(calls()).isZero();
        assertThat(termination()).isEqualTo("KERBEROS_PASSWORD_INVALID: unreadable password (base64 of the run Secret)");
        assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.KINIT)).hasValueSatisfying(f ->
                assertThat(f.eventMessage()).startsWith("Kerberos ticket not obtained (KERBEROS_PASSWORD_INVALID): the password of the Kerberos identity"));
    }

    // --- ADR 0114, lot K3: the keytab (or tokens) from a Secret of the customer's cluster, mounted by the kubelet -------

    /** The kinit environment for a cluster-secret identity: GRAAL_KRB5_KEYTAB_SOURCE, never GRAAL_KRB5_KEYTAB. */
    private Map<String, String> clusterSecretEnv(Path source) {
        Map<String, String> env = new LinkedHashMap<>(this.initEnv);
        env.remove("GRAAL_KRB5_KEYTAB");
        env.put("GRAAL_KRB5_KEYTAB_SOURCE", source.toString());
        return env;
    }

    @Test
    @DisplayName("cluster-secret: the keytab of the volume (read-only) copied 0400 into ITS volume, kinit -k -t; never in the log")
    void clusterKeytabIsCopiedThenUsed() throws Exception {
        Path source = Files.createDirectories(this.dir.resolve("krb5-keytab-source")).resolve("keytab");
        Files.writeString(source, "customer-keytab", StandardCharsets.US_ASCII);
        Files.setPosixFilePermissions(source, perms("r--r-----"));
        Run r = run(clusterSecretEnv(source), Map.of());
        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(calls()).isEqualTo(1);
        assertThat(Files.readString(this.keytab.resolve("run.keytab"))).isEqualTo("customer-keytab");
        assertThat(Files.getPosixFilePermissions(this.keytab.resolve("run.keytab"))).isEqualTo(perms("r--------"));
        assertThat(Files.readString(source)).as("the source is not touched").isEqualTo("customer-keytab");
        assertThat(r.out()).contains("run ticket opened for run/project@ACME.GRAAL").doesNotContain("customer-keytab");
        assertThat(termination()).isEmpty();
    }

    @Test
    @DisplayName("cluster-secret: Secret or key absent (empty optional volume) → KERBEROS_KEYTAB_SECRET_NOT_FOUND, exit 3, NO kinit")
    void anAbsentClusterSecretIsNamed() throws Exception {
        Path absent = this.dir.resolve("krb5-keytab-source").resolve("keytab");
        Run r = run(clusterSecretEnv(absent), Map.of("GRAAL_KRB5_TRIES", "10"));
        assertThat(r.exit()).as(r.out()).isEqualTo(3);
        assertThat(calls()).as("no request to the KDC").isZero();
        assertThat(termination()).isEqualTo("KERBEROS_KEYTAB_SECRET_NOT_FOUND: no keytab in the Secret of the namespace of the infrastructure (Secret or key absent)");
        assertThat(KerberosRunFailures.parse(termination(), KerberosRunFailures.KINIT)).hasValueSatisfying(f ->
                assertThat(f.eventMessage()).startsWith("Kerberos ticket not obtained (KERBEROS_KEYTAB_SECRET_NOT_FOUND): the Secret of the Kerberos identity"));
        assertThat(this.keytab.resolve("run.keytab")).doesNotExist();
    }

    /** The script of the hadoop-tokens init container, extracted from the Job rendered for delegation tokens (lot K3b). */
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
    @DisplayName("tokens (K3b): a Hadoop token file (HDTS) copied 0440 for the run; absent → NOT_FOUND; anything else (service account token) → INVALID, nothing copied")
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
        assertThat(ok.out()).contains("9 bytes").contains("svc-graal@AD.ACME.FR");
        // Security review of #954, minor 4: the principal of a token identity is DECLARED, never verified — the log says so.
        assertThat(ok.out()).contains("DECLARED principal svc-graal@AD.ACME.FR, not verified");
        assertThat(termination()).isEmpty();

        Files.delete(out.resolve("tokens"));
        Files.writeString(source, "eyJhbGciOiJSUzI1NiJ9.service-account-token", StandardCharsets.US_ASCII);
        Run invalid = tokens(source, out);
        assertThat(invalid.exit()).isEqualTo(3);
        assertThat(out.resolve("tokens")).as("nothing reaches the user's code").doesNotExist();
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
    @DisplayName("password: the sidecar renews from the file (kinit's stdin); SIGTERM → exit 0, password erased")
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
        assertThat(out).contains("ticket renewed for run/project@ACME.GRAAL").doesNotContain(PASSWORD, PASSWORD_B64);
        assertThat(this.keytab.resolve("run.password")).doesNotExist();
    }

    @Test
    @DisplayName("password changed in the AD during the run: the sidecar tries only ONCE (permanent KEY_MISMATCH), erases the password")
    void passwordRenewNeverRetriesAMismatch() throws Exception {
        assertThat(run(this.passwordInitEnv, Map.of("FAKE_PASSWORD", PASSWORD, "FAKE_LIFE", "3")).exit()).isZero();
        Files.deleteIfExists(this.calls);
        Process p = builder(this.passwordRenewEnv, Map.of("FAKE_PASSWORD", "changed in the AD", "FAKE_LIFE", "3",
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
    @DisplayName("password: SIGTERM during the kinit attempts (KDC unreachable) → password erased, exit 143")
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

    // --- the REAL MIT binary (toolbox 89ed1ab7) against the REAL KDC (managed KDC image) -------------------------------

    static final String TOOLBOX = System.getProperty("graal.test.toolbox.image",
            "registry.example.com/graal-runtime/toolbox:89ed1ab7d4eba34cbf7b100630f31bb0145d72c1");

    /**
     * Risk §8 of the K2/K3 plan, measured: MIT 1.21.3's {@code kinit} (Alpine, the platform's toolbox) reads the password
     * from its INPUT when it is not a terminal (one line, end of line optional) and writes the prompt on its output.
     * The RENDERED script, run in the toolbox (UID 10002, read-only rootfs, no capability) against the managed KDC image
     * (principal with a password derived from the root key, pre-authentication required, like an AD): right password → TGT,
     * file 0400; wrong → KERBEROS_KEY_MISMATCH, exit 3, and ONLY ONE refused pre-authentication in the KDC log;
     * the sidecar renews from the file; SIGTERM erases it. Docker or an image absent: SKIPPED, and said.
     */
    @Test
    @DisplayName("real MIT 1.21.3: kinit reads the password from stdin; wrong → KEY_MISMATCH, ONE preauth refused by the KDC; renewed; erased on SIGTERM")
    void realMitKinitReadsThePasswordOnStdin() throws Exception {
        assumeTrue(graal.systems.system.KdcKeysTest.dockerHasImage(graal.systems.system.KdcKeysTest.IMAGE),
                "Docker or the KDC image absent (" + graal.systems.system.KdcKeysTest.IMAGE + ")");
        assumeTrue(graal.systems.system.KdcKeysTest.dockerHasImage(TOOLBOX), "toolbox image absent (" + TOOLBOX + ")");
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

            // Wrong one first: a single refused pre-authentication, named reason, nothing written.
            graal.systems.system.KdcKeysTest.Result wrong = graal.systems.system.KdcKeysTest.docker(client.apply("not-the-right-one"));
            assertThat(wrong.exit()).as(wrong.output()).isEqualTo(3);
            // The end message is 0600 for UID 10002 (the script's umask 077): read back by that same UID.
            assertThat(asPlatformUid(work, "/w/term/log")).isEqualTo("KERBEROS_KEY_MISMATCH: kinit: Password incorrect while getting initial credentials");
            assertThat(work.resolve("kt/run.password")).doesNotExist();
            String log = graal.systems.system.KdcKeysTest.docker(List.of("logs", kdc)).output();
            assertThat(log.lines().filter(l -> l.contains("PREAUTH_FAILED") && l.contains("svc@" + realm)).count())
                    .as("ONE request with the wrong password to the KDC\n" + log).isEqualTo(1);

            // Right one: a TGT, the file 0400 for UID 10002 only, nothing in the log.
            graal.systems.system.KdcKeysTest.Result good = graal.systems.system.KdcKeysTest.docker(client.apply(password));
            assertThat(good.exit()).as(good.output()).isZero();
            assertThat(good.output()).contains("run ticket opened for svc@" + realm).doesNotContain(password);
            assertThat(Files.getPosixFilePermissions(work.resolve("kt/run.password"))).isEqualTo(perms("r--------"));
            assertThat(log(kdc)).contains("ISSUE").contains("svc@" + realm + " for krbtgt/" + realm + "@" + realm);

            // The sidecar: renews from the file (58 s margin on a 60 s ticket: every ~2 s), SIGTERM → 0, erased.
            graal.systems.system.KdcKeysTest.Result sidecar = graal.systems.system.KdcKeysTest.docker(List.of("run", "-d", "--name", renew,
                    "--network", "container:" + kdc, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user", "10002:10001",
                    "-v", work + ":/w", "--entrypoint", "/bin/sh", "-e", "GRAAL_KRB5_MODE=renew", "-e", "GRAAL_KRB5_PRINCIPAL=svc@" + realm,
                    "-e", "GRAAL_KRB5_DIR=/w/krb5", "-e", "GRAAL_KRB5_KEYTAB_DIR=/w/kt", "-e", "GRAAL_KRB5_TERMINATION=/w/term/renew",
                    "-e", "GRAAL_KRB5_RENEW_MARGIN=58", "-e", "GRAAL_KRB5_RENEW_RETRY_MIN=1", TOOLBOX, "/w/kerberos-ticket.sh"));
            assertThat(sidecar.exit()).as(sidecar.output()).isZero();
            long before = issued(kdc, realm);
            Thread.sleep(8_000);
            assertThat(issued(kdc, realm) - before).as("TGTs renewed from the password within 8 s").isGreaterThanOrEqualTo(2);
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
