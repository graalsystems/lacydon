// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.billing.Subscription;
import graal.systems.billing.jdbc.R2DbcSubscriptionRepositoryAdapterImpl;
import graal.systems.core.Contact;
import graal.systems.core.FirewallRule;
import graal.systems.core.Group;
import graal.systems.core.Layer;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.firewall.storage.jdbc.R2dbcFirewallRuleRepositoryAdapterImpl;
import graal.systems.iam.jdbc.R2DbcLocalGroupRepositoryAdapterImpl;
import graal.systems.iam.jdbc.R2DbcLocalUserRepositoryAdapterImpl;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.meta.jdbc.R2DbcLayerRepositoryAdapterImpl;
import graal.systems.support.Ticket;
import graal.systems.support.TicketStatus;
import graal.systems.support.jdbc.R2dbcTicketRepositoryAdapterImpl;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl;
import graal.systems.system.storage.job.jdbc.R2dbcProjectRepositoryAdapterImpl;
import graal.systems.system.storage.job.jdbc.R2dbcRuntimeMetadataRepositoryAdapterImpl;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Dette 29, la famille (2026-10-06) : une écriture R2DBC qui désigne UNE ressource compte ses lignes, et
 * zéro ligne n'est plus un succès. Avant, chaque adaptateur chaînait {@code .then()} : un {@code delete}
 * ou un {@code update} hors périmètre (autre locataire), ou sur une ligne déjà supprimée (course entre
 * le {@code find} du domaine et l'écriture), rendait 202/200 sans rien avoir fait.
 *
 * <p>Ici, par module : la ligne d'un locataire A, visée par le locataire B, n'est ni modifiée ni
 * supprimée ET l'appel échoue ({@link NothingWrittenException}, code {@code *_NOT_FOUND} de la
 * ressource, que {@code RefusalStatus} rend en 404) ; le propriétaire écrit toujours ; une seconde
 * suppression échoue. Contre un vrai PostgreSQL migré par Liquibase.</p>
 */
class NothingWrittenTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("nothing_written");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static String one(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** L'appel échoue en NothingWrittenException portant {@code code}. */
    private static void nothingWritten(ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call)
                .isInstanceOf(NothingWrittenException.class)
                .satisfies(e -> assertThat(((NothingWrittenException) e).getError().getCode()).isEqualTo(code));
    }

    @Test
    @DisplayName("system — projet : B ne modifie ni ne supprime le projet de A (404, plus 200/202) ; A le supprime ; une seconde suppression échoue")
    void systemProject() throws Exception {
        R2dbcProjectRepositoryAdapterImpl projects = new R2dbcProjectRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-sys-a");
        Tenant b = tenant("t-sys-b");
        Project project = new Project();
        project.setId(UUID.randomUUID().toString());
        project.setName("Ventes");
        project.setDescription("avant");
        project.setScope("user");
        project.setBadge("#123456");
        project.setCreated(now());
        project.setUpdated(now());
        projects.createProject(a, project).block();

        project.setDescription("ÉCRIT PAR B");
        nothingWritten(() -> projects.updateProject(b, project).block(), "PROJECT_NOT_FOUND");
        nothingWritten(() -> projects.deleteProject(b, project).block(), "PROJECT_NOT_FOUND");
        assertThat(one("select description from s_system.project where id = '" + project.getId() + "'")).as("intact").isEqualTo("avant");

        project.setDescription("après");
        assertThat(projects.updateProject(a, project).block()).isSameAs(project);
        assertThat(one("select description from s_system.project where id = '" + project.getId() + "'")).isEqualTo("après");

        projects.deleteProject(a, project).block();
        assertThat(one("select count(*) from s_system.project where id = '" + project.getId() + "'")).isEqualTo("0");
        nothingWritten(() -> projects.deleteProject(a, project).block(), "PROJECT_NOT_FOUND");
    }

    @Test
    @DisplayName("system — run déjà supprimé et runtime inconnu : la suppression échoue au lieu de réussir à vide")
    void systemAlreadyGone() {
        R2dbcJobRepositoryAdapterImpl jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Job job = new Job();
        job.setId(UUID.randomUUID().toString());
        JobRun run = new JobRun();
        run.setId(UUID.randomUUID().toString());
        nothingWritten(() -> jobs.deleteRunForJob(tenant("t-sys-a"), job, run).block(), "RUN_NOT_FOUND");
        nothingWritten(() -> jobs.deleteJob(tenant("t-sys-a"), job).block(), "JOB_NOT_FOUND");

        R2dbcRuntimeMetadataRepositoryAdapterImpl runtimes = new R2dbcRuntimeMetadataRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        nothingWritten(() -> runtimes.deleteRuntimeById(tenant("t-sys-a"), "runtime-inconnu").block(), "RUNTIME_NOT_FOUND");
        nothingWritten(() -> runtimes.deleteVersionByRuntimeIdAndRuntimeVersionId(tenant("t-sys-a"), "runtime-inconnu", "v").block(), "RUNTIMEVERSION_NOT_FOUND");
    }

    @Test
    @DisplayName("system — run : le PATCH de l'API (updateExistingRun) échoue sur un run disparu ; l'écriture de l'ordonnanceur (updateRun) reste tolérante")
    void systemRunUpdate() throws Exception {
        R2dbcJobRepositoryAdapterImpl jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-run-a");
        Job job = new Job();
        job.setId(UUID.randomUUID().toString());
        JobRun run = new JobRun();
        run.setId(UUID.randomUUID().toString());
        run.setName("r");
        run.setStatus("running");
        run.setUpdated(now());
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            // Seule la ligne du run compte ici : la clé étrangère vers le job est suspendue pour cette session.
            statement.execute("set session_replication_role = replica");
            statement.executeUpdate("insert into s_system.run (id, tenant_id, project_id, job_id, name, status, created, updated) values ('"
                    + run.getId() + "', 't-run-a', 'p-run', '" + job.getId() + "', 'r', 'running', now(), now())");
        }

        run.setStatus("killed");
        nothingWritten(() -> jobs.updateExistingRun(tenant("t-run-b"), job, run).block(), "RUN_NOT_FOUND");
        assertThat(one("select status from s_system.run where id = '" + run.getId() + "'")).as("intact").isEqualTo("running");
        assertThat(jobs.updateExistingRun(a, job, run).block()).isSameAs(run);
        assertThat(one("select status from s_system.run where id = '" + run.getId() + "'")).isEqualTo("killed");

        JobRun gone = new JobRun();
        gone.setId(UUID.randomUUID().toString());
        gone.setName("g");
        gone.setStatus("killed");
        gone.setUpdated(now());
        nothingWritten(() -> jobs.updateExistingRun(a, job, gone).block(), "RUN_NOT_FOUND");
        assertThat(jobs.updateRun(a, job, gone).block()).as("le watcher n'est jamais interrompu").isSameAs(gone);
    }

    @Test
    @DisplayName("meta — couche : B ne la renomme ni ne la supprime (404) ; A la supprime ; une seconde suppression échoue")
    void metaLayer() throws Exception {
        R2DbcLayerRepositoryAdapterImpl layers = new R2DbcLayerRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-meta-a");
        Tenant b = tenant("t-meta-b");
        Layer layer = new Layer();
        layer.setId(UUID.randomUUID().toString());
        layer.setName("Raw");
        layer.setDescription("d");
        layer.setTechnicalName("raw-" + layer.getId());
        layer.setCreated(now());
        layer.setUpdated(now());
        layers.createLayer(a, layer).block();

        layer.setName("ÉCRIT PAR B");
        nothingWritten(() -> layers.updateLayer(b, layer).block(), "LAYER_NOT_FOUND");
        nothingWritten(() -> layers.deleteLayerByIdOrName(b, layer.getId()).block(), "LAYER_NOT_FOUND");
        assertThat(one("select name from s_meta.layer where id = '" + layer.getId() + "'")).isEqualTo("Raw");

        layers.deleteLayerByIdOrName(a, layer.getId()).block();
        nothingWritten(() -> layers.deleteLayerByIdOrName(a, layer.getId()).block(), "LAYER_NOT_FOUND");
    }

    @Test
    @DisplayName("iam — groupe et utilisateur : B ne modifie ni ne supprime le groupe de A (404) ; un utilisateur absent ne se supprime pas en silence")
    void iamGroupAndUser() throws Exception {
        R2DbcLocalGroupRepositoryAdapterImpl groups = new R2DbcLocalGroupRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-iam-a");
        Tenant b = tenant("t-iam-b");
        Group group = new Group();
        group.setId(UUID.randomUUID().toString());
        group.setName("Analystes");
        group.setDescription("d");
        group.setCreated(now());
        group.setUpdated(now());
        groups.createGroup(a, group).block();

        group.setName("ÉCRIT PAR B");
        nothingWritten(() -> groups.updateGroup(b, group).block(), "GROUP_NOT_FOUND");
        nothingWritten(() -> groups.deleteGroupById(b, group.getId()).block(), "GROUP_NOT_FOUND");
        assertThat(one("select name from s_iam.\"group\" where id = '" + group.getId() + "'")).isEqualTo("Analystes");

        groups.deleteGroupById(a, group.getId()).block();
        nothingWritten(() -> groups.deleteGroupById(a, group.getId()).block(), "GROUP_NOT_FOUND");

        R2DbcLocalUserRepositoryAdapterImpl users = new R2DbcLocalUserRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        nothingWritten(() -> users.deleteUserById(b, UUID.randomUUID().toString()).block(), "USER_NOT_FOUND");
    }

    @Test
    @DisplayName("firewall — règle : B ne la modifie ni ne la supprime (404) ; A la supprime")
    void firewallRule() throws Exception {
        R2dbcFirewallRuleRepositoryAdapterImpl rules = new R2dbcFirewallRuleRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-fw-a");
        Tenant b = tenant("t-fw-b");
        FirewallRule rule = new FirewallRule();
        rule.setId(UUID.randomUUID().toString());
        rule.setDescription("avant");
        rule.setType("ingress");
        rule.setProtocol("tcp");
        rule.setPorts("443");
        rule.setSource("10.0.0.0/8");
        rule.setTarget("0.0.0.0/0");
        rule.setCreated(now());
        rule.setUpdated(now());
        rules.createFirewallRule(a, rule).block();

        rule.setDescription("ÉCRIT PAR B");
        nothingWritten(() -> rules.updateFirewallRule(b, rule).block(), "FIREWALL_RULE_NOT_FOUND");
        nothingWritten(() -> rules.deleteFirewallRule(b, rule).block(), "FIREWALL_RULE_NOT_FOUND");
        assertThat(one("select description from s_firewall.firewall_rule where id = '" + rule.getId() + "'")).isEqualTo("avant");

        rules.deleteFirewallRule(a, rule).block();
        assertThat(one("select count(*) from s_firewall.firewall_rule where id = '" + rule.getId() + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("support — ticket : B ne le modifie ni ne le supprime (404) ; A le supprime")
    void supportTicket() throws Exception {
        R2dbcTicketRepositoryAdapterImpl tickets = new R2dbcTicketRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-sup-a");
        Tenant b = tenant("t-sup-b");
        Ticket ticket = new Ticket();
        ticket.setId(UUID.randomUUID().toString());
        ticket.setTitle("avant");
        ticket.setStatus(TicketStatus.OPEN);
        ticket.setCreated(now());
        ticket.setUpdated(now());
        tickets.createTicket(Optional.of(a), ticket).block();

        ticket.setTitle("ÉCRIT PAR B");
        nothingWritten(() -> tickets.updateTicket(b, ticket).block(), "TICKET_NOT_FOUND");
        nothingWritten(() -> tickets.deleteTicketById(b, ticket.getId()).block(), "TICKET_NOT_FOUND");
        assertThat(one("select title from s_support.ticket where id = '" + ticket.getId() + "'")).isEqualTo("avant");

        tickets.deleteTicketById(a, ticket.getId()).block();
        nothingWritten(() -> tickets.deleteTicketById(a, ticket.getId()).block(), "TICKET_NOT_FOUND");
    }

    @Test
    @DisplayName("billing — abonnement : B ne supprime pas celui de A (404) ; A le supprime")
    void billingSubscription() throws Exception {
        R2DbcSubscriptionRepositoryAdapterImpl subscriptions = new R2DbcSubscriptionRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-bill-a");
        Tenant b = tenant("t-bill-b");
        Subscription subscription = new Subscription();
        subscription.setId(UUID.randomUUID().toString());
        subscription.setStatus("active");
        subscription.setContact(new Contact());
        subscription.setCreated(now());
        subscription.setUpdated(now());
        subscriptions.createSubscription(a, subscription).block();

        nothingWritten(() -> subscriptions.deleteSubscription(b, subscription).block(), "SUBSCRIPTION_NOT_FOUND");
        assertThat(one("select count(*) from s_billing.subscription where id = '" + subscription.getId() + "'")).isEqualTo("1");

        subscriptions.deleteSubscription(a, subscription).block();
        assertThat(one("select count(*) from s_billing.subscription where id = '" + subscription.getId() + "'")).isEqualTo("0");
    }
}
