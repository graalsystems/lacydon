package graal.systems.system.timeline.local;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ActivityComment;
import graal.systems.system.ActivityReaction;
import graal.systems.system.Follow;
import graal.systems.system.SocialResource;
import graal.systems.system.TimelineActivity;
import graal.systems.system.TimelineQuery;
import graal.systems.system.TimelineSummary;
import graal.systems.system.adapter.SocialRepositoryAdapter;
import io.r2dbc.spi.Row;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Le stockage du volet social (feat/social, 2026-10-06), dans {@code s_system} : {@code activity},
 * {@code activity_comment}, {@code activity_reaction}, {@code follow}
 * ({@code db.changelog-job-updates-1.6-social.xml}). Horodatages en {@code timestamptz}, liés en UTC
 * par {@code OffsetDateTime} (ADR 0031).
 *
 * <h2>La timeline se calcule, elle ne se recopie pas</h2>
 * <p>L'ancien service (Cassandra) recopiait chaque activité dans la timeline de la cible, de son
 * conteneur, de leurs abonnés et de l'auteur (fan-out à l'écriture). Ici une activité est écrite une
 * fois, avec sa cible, son parent et son ancêtre ; la timeline d'une ressource est une requête sur
 * ces trois colonnes, et celle d'un utilisateur y ajoute ses propres gestes et les ressources qu'il
 * suit — y compris celles suivies APRÈS l'activité, ce que le fan-out ne savait pas faire.</p>
 *
 * <h2>Résolution d'une ressource suivie</h2>
 * <p>{@link #findResource} lit, par identifiant et dans le locataire, les tables qui portent les
 * ressources du {@code ResourceType} du contrat, y compris celles de {@code s_meta} (catalogue, base,
 * table) et de {@code s_iam} (utilisateur) : une lecture d'existence et de rattachement, en lecture
 * seule, plutôt que trois ponts de plus. Le droit, lui, est décidé par le domaine
 * ({@code SocialManager}), sur les mêmes scopes que les routes de ces ressources.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcSocialRepositoryAdapterImpl implements SocialRepositoryAdapter {

    /** Par type : la requête qui rend {@code id, name, created, parent_id, ancestor_id} d'une ressource du locataire. */
    static final Map<String, String> RESOURCES = Map.of(
            SocialResource.PROJECT, "select id, name, created, null as parent_id, null as ancestor_id from s_system.project where tenant_id = :tenant_id and id = :id",
            SocialResource.JOB, "select id, name, created, project_id as parent_id, project_id as ancestor_id from s_system.job where tenant_id = :tenant_id and id = :id",
            SocialResource.WORKFLOW, "select id, name, created, project_id as parent_id, project_id as ancestor_id from s_system.workflow where tenant_id = :tenant_id and id = :id",
            SocialResource.EXPERIMENT, "select id, name, created, project_id as parent_id, project_id as ancestor_id from s_system.experiment where tenant_id = :tenant_id and id = :id",
            SocialResource.ENDPOINT, "select id, name, created, project_id as parent_id, project_id as ancestor_id from s_system.endpoint where tenant_id = :tenant_id and id = :id",
            SocialResource.CATALOG, "select id, name, created, null as parent_id, null as ancestor_id from s_meta.layer where tenant_id = :tenant_id and id = :id",
            SocialResource.DATABASE, "select id, name, created, layer_id as parent_id, layer_id as ancestor_id from s_meta.database where tenant_id = :tenant_id and id = :id",
            SocialResource.TABLE, "select t.id, t.name, t.created, t.database_id as parent_id, d.layer_id as ancestor_id from s_meta.table t "
                    + "left join s_meta.database d on d.tenant_id = t.tenant_id and d.id = t.database_id where t.tenant_id = :tenant_id and t.id = :id",
            SocialResource.USER, "select id, username as name, created, null as parent_id, null as ancestor_id from s_iam.\"user\" where tenant_id = :tenant_id and id = :id");

    /** Le type du parent et de l'ancêtre, par type de ressource. */
    static final Map<String, String[]> PARENTS = Map.of(
            SocialResource.JOB, new String[]{SocialResource.PROJECT, SocialResource.PROJECT},
            SocialResource.WORKFLOW, new String[]{SocialResource.PROJECT, SocialResource.PROJECT},
            SocialResource.EXPERIMENT, new String[]{SocialResource.PROJECT, SocialResource.PROJECT},
            SocialResource.ENDPOINT, new String[]{SocialResource.PROJECT, SocialResource.PROJECT},
            SocialResource.DATABASE, new String[]{SocialResource.CATALOG, SocialResource.CATALOG},
            SocialResource.TABLE, new String[]{SocialResource.DATABASE, SocialResource.CATALOG});

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    // --- ressources ----------------------------------------------------------------------------

    @Override
    public Mono<SocialResource> findResource(Tenant tenant, String type, String id) {
        String sql = RESOURCES.get(type);
        if (sql == null || tenant == null || id == null) {
            return Mono.empty();
        }
        String[] parents = PARENTS.getOrDefault(type, new String[]{null, null});
        return this.databaseClient.sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> {
                    String parentId = row.get("parent_id", String.class);
                    String ancestorId = row.get("ancestor_id", String.class);
                    return new SocialResource(type, row.get("id", String.class), row.get("name", String.class), row.get("created", Instant.class),
                            parentId == null ? null : parents[0], parentId,
                            ancestorId == null ? null : parents[1], ancestorId);
                })
                .one();
    }

    // --- activités -----------------------------------------------------------------------------

    @Override
    public Mono<TimelineActivity> createActivity(TimelineActivity activity) {
        return this.databaseClient.sql("""
                        insert into s_system.activity(id, tenant_id, time, verb, actor_id, target_type, target_id,
                            parent_type, parent_id, ancestor_type, ancestor_id, data)
                        values (:id, :tenant_id, :time, :verb, :actor_id, :target_type, :target_id,
                            :parent_type, :parent_id, :ancestor_type, :ancestor_id, :data)
                        """)
                .bind("id", activity.id())
                .bind("tenant_id", activity.tenantId())
                .bind("time", utc(activity.time()))
                .bind("verb", activity.verb())
                .bind("actor_id", fromOrEmpty(activity.actorId(), String.class))
                .bind("target_type", activity.targetType())
                .bind("target_id", activity.targetId())
                .bind("parent_type", fromOrEmpty(activity.parentType(), String.class))
                .bind("parent_id", fromOrEmpty(activity.parentId(), String.class))
                .bind("ancestor_type", fromOrEmpty(activity.ancestorType(), String.class))
                .bind("ancestor_id", fromOrEmpty(activity.ancestorId(), String.class))
                .bind("data", this.objectMapper.writeValueAsString(activity.data() == null ? Map.of() : activity.data()))
                .then()
                .thenReturn(activity);
    }

    @Override
    public Mono<TimelineActivity> findActivity(Tenant tenant, String activityId) {
        return this.databaseClient.sql("select * from s_system.activity where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", activityId)
                .map((row, meta) -> activity(row))
                .one();
    }

    /** La sélection d'une timeline : la ressource est la cible, le parent ou l'ancêtre — et, pour un utilisateur, l'auteur. */
    private static String selection(String type, boolean following) {
        StringBuilder where = new StringBuilder("""
                ((a.target_type = :type and a.target_id = :id)
                 or (a.parent_type = :type and a.parent_id = :id)
                 or (a.ancestor_type = :type and a.ancestor_id = :id)""");
        if (SocialResource.USER.equals(type)) {
            where.append(" or a.actor_id = :id");
            if (following) {
                // l'espace d'abord : un bloc de texte retire l'indentation de sa première ligne
                where.append(' ').append("""
                         or exists (select 1 from s_system.follow f where f.tenant_id = a.tenant_id and f.follower_id = :id and (
                            (f.resource_type = a.target_type and f.resource_id = a.target_id)
                            or (f.resource_type = a.parent_type and f.resource_id = a.parent_id)
                            or (f.resource_type = a.ancestor_type and f.resource_id = a.ancestor_id)))""");
            }
        }
        return where.append(")").toString();
    }

    @Override
    public Flux<TimelineActivity> findTimeline(Tenant tenant, TimelineQuery query) {
        StringBuilder sql = new StringBuilder("select a.* from s_system.activity a where a.tenant_id = :tenant_id and ")
                .append(selection(query.resourceType(), true));
        if (query.verb() != null) {
            sql.append(" and a.verb = :verb");
        }
        if (query.after() != null) {
            sql.append(" and (a.time < :after_time or (a.time = :after_time and a.id < :after_id))");
        }
        sql.append(" order by a.time desc, a.id desc limit :limit");
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql.toString())
                .bind("tenant_id", tenant.getId())
                .bind("type", query.resourceType())
                .bind("id", query.resourceId())
                .bind("limit", query.limit());
        if (query.verb() != null) {
            spec = spec.bind("verb", query.verb());
        }
        if (query.after() != null) {
            spec = spec.bind("after_time", utc(query.after().time())).bind("after_id", query.after().id());
        }
        return spec.map((row, meta) -> activity(row)).all();
    }

    @Override
    public Flux<TimelineSummary.DayCount> countByDay(Tenant tenant, String type, String id, LocalDate from, LocalDate to) {
        return this.databaseClient.sql("select to_char(a.time at time zone 'UTC', 'YYYY-MM-DD') as day, count(*) as n "
                        + "from s_system.activity a where a.tenant_id = :tenant_id and " + selection(type, false)
                        + " and a.time >= :from and a.time < :to group by day order by day")
                .bind("tenant_id", tenant.getId())
                .bind("type", type)
                .bind("id", id)
                .bind("from", from.atStartOfDay().atOffset(ZoneOffset.UTC))
                .bind("to", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC))
                .map((row, meta) -> new TimelineSummary.DayCount(row.get("day", String.class), row.get("n", Long.class)))
                .all();
    }

    @SuppressWarnings("unchecked")
    private TimelineActivity activity(Row row) {
        Map<String, Object> data;
        try {
            data = this.objectMapper.readValue(row.get("data", String.class), LinkedHashMap.class);
        } catch (RuntimeException e) {
            // une ligne illisible ne doit pas faire tomber toute la timeline du locataire
            log.warn("activité {} : data illisible ({})", row.get("id", String.class), e.getClass().getSimpleName());
            data = new LinkedHashMap<>();
        }
        return new TimelineActivity(row.get("id", String.class), row.get("tenant_id", String.class), instant(row, "time"),
                row.get("verb", String.class), row.get("actor_id", String.class),
                row.get("target_type", String.class), row.get("target_id", String.class),
                row.get("parent_type", String.class), row.get("parent_id", String.class),
                row.get("ancestor_type", String.class), row.get("ancestor_id", String.class),
                data, List.of());
    }

    // --- réactions -----------------------------------------------------------------------------

    @Override
    public Flux<ActivityReaction> findReactions(Tenant tenant, String activityId) {
        return this.databaseClient.sql("""
                        select reaction, count(*) as n, string_agg(user_id, ',' order by created, user_id) as users
                        from s_system.activity_reaction where tenant_id = :tenant_id and activity_id = :activity_id
                        group by reaction order by reaction
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .map((row, meta) -> new ActivityReaction(row.get("reaction", String.class), row.get("n", Long.class),
                        List.copyOf(Arrays.asList(row.get("users", String.class).split(",")))))
                .all();
    }

    @Override
    public Mono<String> findReaction(Tenant tenant, String activityId, String userId) {
        return this.databaseClient.sql("select reaction from s_system.activity_reaction where tenant_id = :tenant_id and activity_id = :activity_id and user_id = :user_id")
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .bind("user_id", userId)
                .map((row, meta) -> row.get("reaction", String.class))
                .one();
    }

    @Override
    public Mono<Void> saveReaction(Tenant tenant, String activityId, String userId, String reaction, Instant time) {
        return this.databaseClient.sql("""
                        insert into s_system.activity_reaction(tenant_id, activity_id, user_id, reaction, created)
                        values (:tenant_id, :activity_id, :user_id, :reaction, :created)
                        on conflict (activity_id, user_id) do update set reaction = excluded.reaction, created = excluded.created
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .bind("user_id", userId)
                .bind("reaction", reaction)
                .bind("created", utc(time))
                .then();
    }

    @Override
    public Mono<Boolean> deleteReaction(Tenant tenant, String activityId, String userId, String reaction) {
        return this.databaseClient.sql("delete from s_system.activity_reaction where tenant_id = :tenant_id and activity_id = :activity_id and user_id = :user_id and reaction = :reaction")
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .bind("user_id", userId)
                .bind("reaction", reaction)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    // --- commentaires --------------------------------------------------------------------------

    @Override
    public Flux<ActivityComment> findComments(Tenant tenant, String activityId) {
        return this.databaseClient.sql("select * from s_system.activity_comment where tenant_id = :tenant_id and activity_id = :activity_id order by created, id")
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .map((row, meta) -> comment(row))
                .all();
    }

    @Override
    public Mono<ActivityComment> findComment(Tenant tenant, String activityId, String commentId) {
        return this.databaseClient.sql("select * from s_system.activity_comment where tenant_id = :tenant_id and activity_id = :activity_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .bind("id", commentId)
                .map((row, meta) -> comment(row))
                .one();
    }

    @Override
    public Mono<ActivityComment> createComment(ActivityComment comment) {
        return this.databaseClient.sql("""
                        insert into s_system.activity_comment(id, tenant_id, activity_id, user_id, comment, created, updated)
                        values (:id, :tenant_id, :activity_id, :user_id, :comment, :created, :updated)
                        """)
                .bind("id", comment.id())
                .bind("tenant_id", comment.tenantId())
                .bind("activity_id", comment.activityId())
                .bind("user_id", comment.userId())
                .bind("comment", comment.comment())
                .bind("created", utc(comment.created()))
                .bind("updated", utc(comment.updated()))
                .then()
                .thenReturn(comment);
    }

    @Override
    public Mono<ActivityComment> updateComment(ActivityComment comment) {
        return this.databaseClient.sql("""
                        update s_system.activity_comment set comment = :comment, updated = :updated
                        where tenant_id = :tenant_id and activity_id = :activity_id and id = :id and user_id = :user_id
                        """)
                .bind("comment", comment.comment())
                .bind("updated", utc(comment.updated()))
                .bind("tenant_id", comment.tenantId())
                .bind("activity_id", comment.activityId())
                .bind("id", comment.id())
                .bind("user_id", comment.userId())
                .then()
                .thenReturn(comment);
    }

    @Override
    public Mono<Boolean> deleteComment(Tenant tenant, String activityId, String commentId) {
        return this.databaseClient.sql("delete from s_system.activity_comment where tenant_id = :tenant_id and activity_id = :activity_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("activity_id", activityId)
                .bind("id", commentId)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    private static ActivityComment comment(Row row) {
        return new ActivityComment(row.get("id", String.class), row.get("tenant_id", String.class), row.get("activity_id", String.class),
                row.get("user_id", String.class), row.get("comment", String.class), instant(row, "created"), instant(row, "updated"));
    }

    // --- abonnements ---------------------------------------------------------------------------

    @Override
    public Flux<Follow> findFollowers(Tenant tenant, String type, String id) {
        return this.databaseClient.sql("select * from s_system.follow where tenant_id = :tenant_id and resource_type = :type and resource_id = :id order by created, follower_id")
                .bind("tenant_id", tenant.getId())
                .bind("type", type)
                .bind("id", id)
                .map((row, meta) -> follow(row))
                .all();
    }

    @Override
    public Flux<Follow> findFollowing(Tenant tenant, String followerId) {
        return this.databaseClient.sql("select * from s_system.follow where tenant_id = :tenant_id and follower_id = :follower_id order by created, resource_type, resource_id")
                .bind("tenant_id", tenant.getId())
                .bind("follower_id", followerId)
                .map((row, meta) -> follow(row))
                .all();
    }

    @Override
    public Mono<Follow> findFollow(Tenant tenant, String type, String id, String followerId) {
        return this.databaseClient.sql("select * from s_system.follow where tenant_id = :tenant_id and resource_type = :type and resource_id = :id and follower_id = :follower_id")
                .bind("tenant_id", tenant.getId())
                .bind("type", type)
                .bind("id", id)
                .bind("follower_id", followerId)
                .map((row, meta) -> follow(row))
                .one();
    }

    @Override
    public Mono<Boolean> createFollow(Follow follow) {
        return this.databaseClient.sql("""
                        insert into s_system.follow(id, tenant_id, resource_type, resource_id, follower_id, created)
                        values (:id, :tenant_id, :type, :resource_id, :follower_id, :created)
                        on conflict (tenant_id, resource_type, resource_id, follower_id) do nothing
                        """)
                .bind("id", follow.id())
                .bind("tenant_id", follow.tenantId())
                .bind("type", follow.resourceType())
                .bind("resource_id", follow.resourceId())
                .bind("follower_id", follow.followerId())
                .bind("created", utc(follow.created()))
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Boolean> deleteFollow(Tenant tenant, String type, String id, String followerId) {
        return this.databaseClient.sql("delete from s_system.follow where tenant_id = :tenant_id and resource_type = :type and resource_id = :id and follower_id = :follower_id")
                .bind("tenant_id", tenant.getId())
                .bind("type", type)
                .bind("id", id)
                .bind("follower_id", followerId)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    private static Follow follow(Row row) {
        return new Follow(row.get("id", String.class), row.get("tenant_id", String.class), row.get("resource_type", String.class),
                row.get("resource_id", String.class), row.get("follower_id", String.class), instant(row, "created"));
    }

    // --- dates ---------------------------------------------------------------------------------

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
