package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.RunRetentionRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Lots L3 et L4 : ce que le manager garde, à quelle taille, et ce qu'il rend. */
class RunRetentionManagerTest {

    private static final Instant NOW = Instant.parse("2026-10-21T12:00:00Z");

    private final RunRetentionRepositoryAdapter repository = Mockito.mock(RunRetentionRepositoryAdapter.class);
    private final InstantFactory instants = Mockito.mock(InstantFactory.class);
    private final Tenant tenant = tenant();
    private final JobRun run = run();

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("t-1");
        return t;
    }

    private static JobRun run() {
        JobRun r = new JobRun();
        r.setId("run-1");
        r.setJobId("job-1");
        r.setCreated(Instant.parse("2026-10-21T11:00:00Z"));
        return r;
    }

    private RunRetentionManager manager(int maxBytes, int days) {
        Mockito.when(this.instants.now()).thenReturn(NOW);
        return new RunRetentionManager(this.repository, this.instants, maxBytes, days);
    }

    @Test
    @DisplayName("un journal sous le plafond est gardé tel quel, sans signalement")
    void smallLogIsKept() {
        assertThat(RunRetentionManager.truncate("a\nb\n", 1000)).isEqualTo(new RunRetentionManager.Truncated("a\nb\n", false));
    }

    @Test
    @DisplayName("1 Mio : la FIN est gardée, le début retiré et signalé par une ligne explicite, le total reste sous le plafond")
    void logOverOneMibKeepsTheTail() {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (sb.length() < 2 * 1024 * 1024) {
            sb.append("2026-10-21T10:00:00Z ligne ").append(i++).append('\n');
        }
        String log = sb.toString();
        String last = "2026-10-21T10:00:00Z ligne " + (i - 1);

        RunRetentionManager.Truncated kept = RunRetentionManager.truncate(log, RunRetentionManager.DEFAULT_LOG_MAX_BYTES);

        assertThat(kept.truncated()).isTrue();
        assertThat(kept.content().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(RunRetentionManager.DEFAULT_LOG_MAX_BYTES);
        assertThat(kept.content()).startsWith("[graal] début du journal tronqué : ");
        assertThat(kept.content()).endsWith(last + "\n");
        // la première ligne gardée est entière
        String firstKept = kept.content().split("\n")[1];
        assertThat(firstKept).startsWith("2026-10-21T10:00:00Z ligne ").matches(".* ligne \\d+");
        // le début n'est plus là
        assertThat(kept.content()).doesNotContain("ligne 0\n");
    }

    @Test
    @DisplayName("la coupe ne casse jamais un caractère UTF-8 en deux")
    void cutNeverSplitsACharacter() {
        String log = "é".repeat(5000);
        RunRetentionManager.Truncated kept = RunRetentionManager.truncate(log, 1000);

        assertThat(kept.truncated()).isTrue();
        assertThat(kept.content()).doesNotContain("�");
        assertThat(kept.content().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1000);
    }

    @Test
    @DisplayName("record : journal tronqué et rapport d'exécution rangés sous le locataire et le run ; rien à ranger, rien d'écrit")
    void recordStoresBoth() {
        Mockito.when(this.repository.saveLog(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.saveReport(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(Mono.empty());
        RunRetentionManager manager = manager(2000, 30);

        manager.record(this.tenant, this.run, "x".repeat(5000), Map.of("steps", List.of())).block();

        Mockito.verify(this.repository).saveLog(Mockito.eq(this.tenant), Mockito.eq("job-1"), Mockito.eq("run-1"),
                Mockito.argThat(c -> c.getBytes(StandardCharsets.UTF_8).length <= 2000 && c.startsWith("[graal]")), Mockito.eq(true), Mockito.eq(NOW));
        Mockito.verify(this.repository).saveReport(this.tenant, "job-1", "run-1", "{\"steps\":[]}", NOW);

        Mockito.clearInvocations(this.repository);
        manager.record(this.tenant, this.run, "", Map.of("pas", "un document")).block();
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("un échec d'écriture n'échoue pas la fin du run")
    void aFailedWriteDoesNotFail() {
        Mockito.when(this.repository.saveLog(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any()))
                .thenReturn(Mono.error(new IllegalStateException("base indisponible")));

        manager(2000, 30).record(this.tenant, this.run, "ligne", null).block();
    }

    @Test
    @DisplayName("lecture de la base : lignes horodatées au format de l'API, curseur sur la dernière, ligne de troncature rattachée à la suivante")
    void storedLogsAreServedAsEntries() {
        Mockito.when(this.repository.findLog(this.tenant, "run-1")).thenReturn(Mono.just(
                "[graal] début du journal tronqué : 10 octets omis\n2026-10-21T11:00:01.5Z premier\n2026-10-21T11:00:02Z second\n"));

        var page = manager(2000, 30).findLogs(this.tenant, this.run).block();

        assertThat(page.getLogs()).extracting("message").containsExactly("[graal] début du journal tronqué : 10 octets omis", "premier", "second");
        assertThat(page.getLogs().get(0).getAt()).isEqualTo(this.run.getCreated());
        assertThat(page.getLogs().get(2).getAt()).isEqualTo(Instant.parse("2026-10-21T11:00:02Z"));
        assertThat(page.getCursor()).isNotBlank();
    }

    @Test
    @DisplayName("rien en base : lecture vide (la route répond alors comme avant) ; sans rapport : 200 à listes vides")
    void nothingKept() {
        Mockito.when(this.repository.findLog(this.tenant, "run-1")).thenReturn(Mono.empty());
        Mockito.when(this.repository.findReport(this.tenant, "run-1")).thenReturn(Mono.empty());
        RunRetentionManager manager = manager(2000, 30);

        assertThat(manager.findLogs(this.tenant, this.run).block()).isNull();
        var report = manager.findReport(this.tenant, this.run).block();
        assertThat(report.getRunId()).isEqualTo("run-1");
        assertThat(report.isAvailable()).isFalse();
        assertThat(report.getSteps()).isEmpty();
    }

    @Test
    @DisplayName("purge : tout ce qui a plus de 30 jours ; 0 jour coupe la purge")
    void purgeIsThirtyDays() {
        Mockito.when(this.repository.purgeBefore(Mockito.any())).thenReturn(Mono.just(7L));
        Mockito.when(this.repository.purgeMeasuresBefore(Mockito.any())).thenReturn(Mono.just(0L));
        RunRetentionManager manager = manager(2000, 30);

        assertThat(manager.purgeExpired().block()).isEqualTo(7L);
        Mockito.verify(this.repository).purgeBefore(NOW.minus(Duration.ofDays(30)));

        Mockito.clearInvocations(this.repository);
        assertThat(manager(2000, 0).purgeExpired().block()).isZero();
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("suppression d'un job, de plusieurs, d'un run, d'un locataire : le stockage est purgé ; un échec n'échoue pas la suppression")
    void forgetDelegatesAndNeverFails() {
        RunRetentionManager manager = manager(2000, 30);
        Mockito.when(this.repository.deleteForJobs(this.tenant, java.util.List.of("job-1"))).thenReturn(Mono.just(2L));
        Mockito.when(this.repository.deleteForJobs(this.tenant, java.util.List.of("a", "b"))).thenReturn(Mono.just(4L));
        Mockito.when(this.repository.deleteForRun(this.tenant, "run-1")).thenReturn(Mono.just(2L));
        Mockito.when(this.repository.deleteForTenant(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base indisponible")));

        manager.forgetJob(this.tenant, "job-1").block();
        manager.forgetJobs(this.tenant, java.util.List.of("a", "b")).block();
        manager.forgetRun(this.tenant, "run-1").block();
        manager.forgetTenant(this.tenant).block(); // l'échec est journalisé, pas propagé

        Mockito.verify(this.repository).deleteForJobs(this.tenant, java.util.List.of("job-1"));
        Mockito.verify(this.repository).deleteForJobs(this.tenant, java.util.List.of("a", "b"));
        Mockito.verify(this.repository).deleteForRun(this.tenant, "run-1");
        Mockito.verify(this.repository).deleteForTenant(this.tenant);
    }
}
