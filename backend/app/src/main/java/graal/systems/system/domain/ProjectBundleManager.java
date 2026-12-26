package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.CronSchedule;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.ProjectBundle;
import graal.systems.system.ProjectBundle.Kind;
import graal.systems.system.ProjectBundle.Reference;
import graal.systems.system.ProjectImportChoices;
import graal.systems.system.ProjectImportPlan;
import graal.systems.system.ProjectImportResult;
import graal.systems.system.RunOnceSchedule;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Trigger;
import graal.systems.system.Workflow;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectInventoryAdapter;
import graal.systems.system.adapter.ProjectInventoryAdapter.Entry;
import graal.systems.system.adapter.TriggerRepositoryAdapter;
import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.system.adapter.WorkflowAiAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.domain.bundle.BundleJson;
import graal.systems.system.ReferenceText;
import graal.systems.system.port.ApplyManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.ProjectBundleInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The definitions of a project leave the platform and come back (ADR 0137).
 *
 * <p><b>Names.</b> A body is what the API returns, and every identifier the platform knows is replaced, wherever it is
 * written, by a reference ({@link ReferenceText}). No code by type of job: the next type works without a line here.</p>
 *
 * <p><b>Rights.</b> A name is only given out when the caller may read the object. A project is read under
 * {@code /project/read}, planned and written under {@code /project/edit}, both checked before anything is read; every
 * write then goes through {@link ApplyManagerInputPort}, so through the managers, their checks and their quotas.</p>
 *
 * <p><b>Secrets.</b> The fields that hold one are removed ({@link #strip}) and are refused in a bundle; an update keeps
 * the value the target has.</p>
 */
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class ProjectBundleManager implements ProjectBundleInputPort {

    private static final String INSTANCE_TYPE = "instance-type";
    /**
     * What the platform itself writes at the root of a definition. By kind: the {@code scope} of a job is one of them, that
     * of an HTTP connection is what a person asks an OAuth server for.
     */
    static final Map<Kind, Set<String>> PLATFORM_FIELDS = Map.of(
            Kind.CONNECTION, Set.of("id", "project_id", "owner", "created", "updated", "managed"),
            Kind.JOB, Set.of("id", "project_id", "owner", "created", "updated", "scope", "bridge_id"),
            Kind.WORKFLOW, Set.of("id", "project_id", "owner", "created", "updated"),
            Kind.TRIGGER, Set.of("id", "project_id", "owner", "created", "updated", "hook_url", "last_fired_at", "baselined", "baselined_all", "secret"));
    private static final String SECRET_VALUE = "secret_value";
    private static final int READS_AT_ONCE = 8;

    private final RbacService rbacService;
    private final ProjectInventoryAdapter inventory;
    private final JobRepositoryAdapter jobs;
    private final WorkflowRepositoryAdapter workflows;
    private final DataConnectionRepositoryAdapter connections;
    private final TriggerRepositoryAdapter triggers;
    private final IdentityRepositoryAdapter identities;
    private final UserRepositoryAdapter users;
    private final ObjectProvider<WorkflowAiAdapter> ai;
    private final LibraryManagerInputPort libraries;
    private final ApplyManagerInputPort apply;
    private final ObjectMapper objectMapper;

    // ---------------------------------------------------------------- what a project holds

    /** A definition of a project: as stored ({@code full}) and as a bundle starts from it ({@code body}, identifiers inside). */
    private record Held(Kind kind, String id, String name, JsonNode full, ObjectNode body, int secretValues, boolean readable) {
    }

    /** Every identifier of the tenant, and what each one is, seen from one project. */
    private final class Catalogue {
        private final Tenant tenant;
        private final Project project;
        private final Map<String, Entry> byId = new LinkedHashMap<>();
        private final Map<String, Entry> instanceTypes = new HashMap<>();
        private final Map<String, String> projectNames = new HashMap<>();
        private final Map<String, Mono<Boolean>> readable = new ConcurrentHashMap<>();
        /** The rights on a whole project, asked once: they answer for most of its objects. */
        private final Map<Scope, Mono<Boolean>> onProjects = new ConcurrentHashMap<>();
        private ReferenceText.Identifiers identifiers;

        private Catalogue(Tenant tenant, Project project, List<Entry> entries) {
            this.tenant = tenant;
            this.project = project;
            for (Entry entry : entries) {
                add(entry);
            }
        }

        private void add(Entry entry) {
            if (entry.id() == null || entry.id().isBlank()) {
                return;
            }
            if (INSTANCE_TYPE.equals(entry.kind())) {
                this.instanceTypes.put(entry.id(), entry);
                return;
            }
            if ("project".equals(entry.kind())) {
                this.projectNames.put(entry.id(), entry.name());
            }
            this.byId.put(entry.id(), entry);
            this.identifiers = null;
        }

        /** Every identifier that a text may cite, prepared once. */
        ReferenceText.Identifiers identifiers() {
            if (this.identifiers == null) {
                this.identifiers = ReferenceText.Identifiers.of(this.byId.keySet());
            }
            return this.identifiers;
        }

        /** The name an object has in a bundle of this project, or {@code null} when it has none. */
        Reference referenceOf(Entry entry) {
            if ("tenant".equals(entry.kind())) {
                return new Reference("tenant", ".");
            }
            if ("project".equals(entry.kind()) && entry.id().equals(this.project.getId())) {
                return new Reference("project", ".");
            }
            if (entry.name() == null || entry.name().isBlank()) {
                return null;
            }
            boolean scoped = "job".equals(entry.kind()) || "workflow".equals(entry.kind()) || "connection".equals(entry.kind());
            if (scoped && !this.project.getId().equals(entry.projectId())) {
                String owner = this.projectNames.get(entry.projectId());
                return owner == null ? null : new Reference("external-" + entry.kind(), slashed(owner) + '/' + slashed(entry.name()));
            }
            return new Reference(entry.kind(), entry.name());
        }

        private static String slashed(String name) {
            return name.replace("\\", "\\\\").replace("/", "\\/");
        }

        /** The rule the API itself applies to a read of this object. */
        Mono<Boolean> mayRead(Entry entry) {
            return this.readable.computeIfAbsent(entry.kind() + ' ' + entry.id(), k -> read(entry).cache());
        }

        private Mono<Boolean> any(List<Scope> scopes) {
            if (scopes.isEmpty()) {
                return Mono.just(false);
            }
            if (scopes.size() == 1 && CommonActions.PROJECT.equals(scopes.getFirst().getType())) {
                return this.onProjects.computeIfAbsent(scopes.getFirst(),
                        s -> rbacService.hasAnyPermissions(this.tenant, List.of(s)).defaultIfEmpty(false).cache());
            }
            return rbacService.hasAnyPermissions(this.tenant, scopes).defaultIfEmpty(false);
        }

        private Mono<Boolean> read(Entry entry) {
            String id = entry.id();
            Scope ofProject = entry.projectId() == null ? null : Scope.of(CommonActions.PROJECT, entry.projectId(), CommonActions.PROJECT_READ);
            List<Scope> scopes = switch (entry.kind()) {
                case "job" -> List.of(ofProject, Scope.of(CommonActions.JOB, id, CommonActions.JOB_READ));
                case "workflow" -> List.of(Scope.of(CommonActions.WORKFLOW, id, CommonActions.WORKFLOW_READ),
                        Scope.of(CommonActions.PROJECT, entry.projectId(), CommonActions.WORKFLOW_READ));
                case "project" -> List.of(Scope.of(CommonActions.PROJECT, id, CommonActions.PROJECT_READ));
                case "secret" -> List.of(Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ));
                case "bucket" -> List.of(Scope.of(CommonActions.BUCKET, id, CommonActions.BUCKET_READ));
                case "stream" -> List.of(Scope.of(CommonActions.STREAM, id, CommonActions.STREAM_READ));
                case "datawarehouse" -> List.of(Scope.of(CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_READ));
                case "datastore" -> List.of(Scope.of(CommonActions.DATASTORE, id, CommonActions.DATASTORE_READ));
                case "infrastructure" -> List.of(Scope.of(CommonActions.INFRASTRUCTURE, id, CommonActions.INFRASTRUCTURE_READ));
                case "device" -> List.of(Scope.of(CommonActions.DEVICE, id, CommonActions.DEVICE_READ));
                case "identity" -> List.of(Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_READ),
                        Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_USE));
                case "user" -> List.of(Scope.of(CommonActions.USER, id, CommonActions.USER_READ));
                // The catalogue of instance types and the list of code files are open to every member of the tenant.
                case "tenant", "library", "instance-type" -> null;
                // Another object of the tenant without a rule of its own here: its name is for a tenant administrator.
                default -> ofProject != null ? List.of(ofProject)
                        : List.of(Scope.of(CommonActions.TENANT, this.tenant.getId(), CommonActions.TENANT_ADMIN));
            };
            if (scopes == null) {
                return Mono.just(true);
            }
            if (scopes.isEmpty()) {
                return Mono.just(false);
            }
            // Any one of the scopes is enough: the one on a project is remembered, and asked first.
            Mono<Boolean> own = any(scopes.stream().filter(s -> CommonActions.PROJECT.equals(s.getType())).toList())
                    .flatMap(ok -> ok ? Mono.just(true)
                            : any(scopes.stream().filter(s -> !CommonActions.PROJECT.equals(s.getType())).toList()));
            // An object of another project is named with its project: both names have to be readable.
            if (("job".equals(entry.kind()) || "workflow".equals(entry.kind()) || "connection".equals(entry.kind()))
                    && !this.project.getId().equals(entry.projectId())) {
                return own.flatMap(ok -> ok ? rbacService.hasAnyPermissions(this.tenant,
                        List.of(Scope.of(CommonActions.PROJECT, entry.projectId(), CommonActions.PROJECT_READ))).defaultIfEmpty(false) : Mono.just(false));
            }
            return own;
        }
    }

    private Mono<Catalogue> catalogue(Tenant tenant, Project project) {
        Flux<Entry> people = this.identities.findIdentities(tenant)
                .map(i -> new Entry("identity", i.getId(), i.getName(), null))
                .concatWith(this.users.findUsers(tenant).map(u -> new Entry("user", u.getId(), u.getUsername(), null)));
        WorkflowAiAdapter indexes = this.ai.getIfAvailable();
        Flux<Entry> rag = indexes == null ? Flux.empty()
                : indexes.ragIndexes(tenant, project.getId()).onErrorResume(InternalException.class, e -> Flux.empty());
        return Flux.concat(Flux.just(new Entry("tenant", tenant.getId(), ".", null)), this.inventory.entries(tenant), people, rag)
                .collectList()
                .map(entries -> new Catalogue(tenant, project, entries));
    }

    /** The definitions of a project, identifiers still inside, sorted by kind and name. */
    private Mono<List<Held>> held(Catalogue catalogue) {
        Tenant tenant = catalogue.tenant;
        String projectId = catalogue.project.getId();
        Flux<Held> ofCatalogue = Flux.fromIterable(catalogue.byId.values())
                .filter(e -> projectId.equals(e.projectId()))
                // Read side by side, in order: one object after the other takes half a minute for a thousand of them.
                .flatMapSequential(e -> switch (e.kind()) {
                    case "job" -> this.jobs.findJobByJobId(tenant, e.id()).flatMap(job -> held(catalogue, Kind.JOB, e, job));
                    case "workflow" -> this.workflows.findWorkflowById(tenant, e.id()).flatMap(w -> held(catalogue, Kind.WORKFLOW, e, w));
                    default -> Mono.empty();
                }, READS_AT_ONCE);
        // A connection the platform manages is not a definition: it comes with its resource, and is cited by name.
        Flux<Held> ofConnections = this.connections.findConnections(tenant, projectId)
                .filter(c -> !c.platformManaged())
                .flatMapSequential(c -> held(catalogue, Kind.CONNECTION, new Entry("connection", c.getId(), c.getName(), projectId), c), READS_AT_ONCE);
        Flux<Held> ofTriggers = this.triggers.findByProject(tenant, projectId)
                .concatMap(t -> this.rbacService.hasAnyPermissions(tenant, List.of(
                                Scope.of(CommonActions.PROJECT, projectId, CommonActions.RUN_CREATE),
                                Scope.of(CommonActions.PROJECT, projectId, CommonActions.RUN_READ),
                                Scope.of(t.getTargetKind(), t.getTargetId(), CommonActions.RUN_CREATE),
                                Scope.of(t.getTargetKind(), t.getTargetId(), CommonActions.RUN_READ)))
                        .defaultIfEmpty(false)
                        .publishOn(Schedulers.boundedElastic())
                        .map(ok -> heldOf(Kind.TRIGGER, t.getId(), t.getName(), t, catalogue, ok)));
        return Flux.concat(ofCatalogue, ofConnections, ofTriggers)
                .collectSortedList(Comparator.comparing(Held::kind).thenComparing(h -> Objects.toString(h.name(), "")).thenComparing(Held::id));
    }

    private Mono<Held> held(Catalogue catalogue, Kind kind, Entry entry, Object value) {
        return catalogue.mayRead(entry).publishOn(Schedulers.boundedElastic())
                .map(ok -> heldOf(kind, entry.id(), entry.name(), value, catalogue, ok));
    }

    private Held heldOf(Kind kind, String id, String name, Object value, Catalogue catalogue, boolean readable) {
        ObjectNode full = this.objectMapper.valueToTree(value);
        ObjectNode body = full.deepCopy();
        PLATFORM_FIELDS.get(kind).forEach(body::remove);
        int secrets = strip(kind, body);
        return new Held(kind, id, name, full, (ObjectNode) BundleJson.canonical(body), secrets, readable);
    }

    // ---------------------------------------------------------------- secrets

    /** Removes what holds a secret, and counts the values removed. */
    private static int strip(Kind kind, ObjectNode body) {
        int removed = 0;
        if (kind == Kind.JOB && body.get("options") instanceof ObjectNode options) {
            for (ObjectNode repository : repositories(options)) {
                removed += drop(repository, "password");
            }
            // Only a docker job of long ago has one: the platform refuses it at any write, and no run reads it.
            removed += drop(options, "credentials");
        }
        return removed + stripNested(body);
    }

    /**
     * The git repositories in the options of a job, each with the password it is cloned with: the project of a dbt job, the
     * main file of a JVM one, the Python files of a Spark one. Any field: a type of job brings its own.
     */
    private static List<ObjectNode> repositories(JsonNode options) {
        List<ObjectNode> found = new ArrayList<>();
        options.properties().forEach(option -> {
            List<JsonNode> values = new ArrayList<>();
            if (option.getValue().isArray()) {
                option.getValue().forEach(values::add);
            } else {
                values.add(option.getValue());
            }
            for (JsonNode value : values) {
                if (value instanceof ObjectNode one && ("repository".equals(option.getKey()) || "git".equals(one.path("type").asString("")))) {
                    found.add(one);
                }
            }
        });
        return found;
    }

    private static int stripNested(JsonNode node) {
        int removed = 0;
        if (node instanceof ObjectNode object) {
            if (object.get("libraries") instanceof ArrayNode list) {
                for (JsonNode library : list) {
                    if (library instanceof ObjectNode l) {
                        removed += drop(l, "password");
                    }
                }
            }
            if (object.get("notifications") instanceof ObjectNode notifications) {
                for (JsonNode list : notifications) {
                    for (JsonNode item : list) {
                        if (item instanceof ObjectNode n) {
                            removed += drop(n, "headers") + drop(n, "connection_string") + drop(n, "key");
                            // A webhook's signing secret; the `secret` of a Teams notification is the id of one.
                            if ("webhook".equals(n.path("type").asString(""))) {
                                removed += drop(n, "secret");
                                n.remove("id");
                            }
                        }
                    }
                }
            }
            for (Map.Entry<String, JsonNode> property : object.properties()) {
                if ("tasks".equals(property.getKey())) {
                    for (JsonNode task : property.getValue()) {
                        removed += stripNested(task);
                    }
                }
            }
        }
        return removed;
    }

    private static int drop(ObjectNode node, String field) {
        JsonNode value = node.remove(field);
        return value == null || value.isNull() || value.isString() && value.asString().isEmpty() || value.isContainer() && value.isEmpty() ? 0 : 1;
    }

    /** An update keeps the secrets the target holds, at the places a bundle does not carry them. */
    private static void keepSecrets(JsonNode existing, ObjectNode next) {
        List<ObjectNode> before = repositories(existing.path("options"));
        repositories(next.path("options")).forEach(repository -> keepPassword(before, repository));
        if (next.get("libraries") instanceof ArrayNode list) {
            for (JsonNode library : list) {
                if (library instanceof ObjectNode l) {
                    keepPassword(existing.path("libraries"), l);
                }
            }
        }
        if (next.get("notifications") instanceof ObjectNode notifications) {
            for (Map.Entry<String, JsonNode> list : notifications.properties()) {
                for (JsonNode item : list.getValue()) {
                    for (JsonNode old : existing.path("notifications").path(list.getKey())) {
                        if (item instanceof ObjectNode n && n.path("type").equals(old.path("type")) && n.path("url").equals(old.path("url"))
                                && n.path("data").equals(old.path("data"))) {
                            copy(old, n, "id");
                            copy(old, n, "headers");
                            copy(old, n, "connection_string");
                        }
                    }
                }
            }
        }
    }

    /** Never for another address than the one it was given for; for another user of it, only when nothing says which. */
    private static void keepPassword(Iterable<? extends JsonNode> before, ObjectNode repository) {
        JsonNode same = null;
        for (JsonNode old : before) {
            if (repository.has("url") && repository.path("url").equals(old.path("url"))
                    && (same == null || repository.path("username").equals(old.path("username")))) {
                same = old;
            }
        }
        if (same != null) {
            copy(same, repository, "password");
        }
    }

    private static void copy(JsonNode from, ObjectNode to, String field) {
        JsonNode value = from.get(field);
        if (value != null && !value.isNull()) {
            to.set(field, value);
        }
    }

    // ---------------------------------------------------------------- writing references

    private static boolean instanceTypeField(String field) {
        return field != null && field.endsWith("instance_type");
    }

    /** What each cited identifier is written as, and those identifiers prepared once for all the bodies. */
    private record Names(Map<String, Reference> references, ReferenceText.Identifiers identifiers) {
        private String write(String text) {
            return ReferenceText.write(text, this.identifiers, this.references);
        }
    }

    /** The identifiers that the bodies cite, in the order a reader of the bundle meets them. */
    private static Set<String> cited(List<JsonNode> bodies, Catalogue catalogue) {
        Set<String> found = new LinkedHashSet<>();
        for (JsonNode body : bodies) {
            BundleJson.bodyStrings(body, text -> found.addAll(ReferenceText.cited(text, catalogue.identifiers())));
        }
        return found;
    }

    /**
     * What each cited identifier is written as. An object the caller may not read, and two objects of one name, are
     * written by their kind and a number: never their identifier, and never a name that stands for two.
     */
    private Mono<Names> names(List<JsonNode> bodies, Catalogue catalogue) {
        Mono<List<String>> withLibraries = knowLibraries(bodies, catalogue)
                .publishOn(Schedulers.boundedElastic())
                .then(Mono.fromSupplier(() -> List.copyOf(cited(bodies, catalogue))));
        return withLibraries.flatMap(ids -> Flux.fromIterable(ids)
                .concatMap(id -> catalogue.mayRead(catalogue.byId.get(id)).map(ok -> {
                    Reference reference = ok ? catalogue.referenceOf(catalogue.byId.get(id)) : null;
                    return Map.entry(id, java.util.Optional.ofNullable(reference));
                }))
                .collectList()
                .map(found -> {
                    Map<Reference, Integer> uses = new HashMap<>();
                    found.forEach(f -> f.getValue().ifPresent(r -> uses.merge(r, 1, Integer::sum)));
                    // An object without a name can not be cited by it.
                    Map<String, Integer> numbers = new HashMap<>();
                    Map<String, Reference> names = new HashMap<>();
                    found.forEach(f -> {
                        Reference reference = f.getValue()
                                .filter(r -> r.name() != null && !r.name().isBlank() && uses.get(r) == 1).orElse(null);
                        if (reference == null) {
                            String kind = catalogue.byId.get(f.getKey()).kind();
                            reference = new Reference("?" + kind, Integer.toString(numbers.merge(kind, 1, Integer::sum)));
                        }
                        names.put(f.getKey(), reference);
                    });
                    return new Names(names, ReferenceText.Identifiers.of(names.keySet()));
                }));
    }

    /** A code file is named by its file name, which the library storage knows and the database does not. */
    private Mono<Void> knowLibraries(List<JsonNode> bodies, Catalogue catalogue) {
        Set<String> keys = new LinkedHashSet<>();
        bodies.forEach(body -> libraryKeys(body, keys));
        return Flux.fromIterable(keys)
                // Deferred: a tenant whose library storage is not set up refuses at once, and still has a project to export.
                .concatMap(key -> Mono.defer(() -> this.libraries.findMetadataForId(catalogue.tenant, key))
                        .map(metadata -> Objects.toString(metadata.getFilename(), ""))
                        // No library storage, so no library: the key is then what a person typed. An outage is not an absence.
                        .onErrorResume(InternalException.class, e -> Mono.empty())
                        .filter(name -> !name.isBlank())
                        .doOnNext(name -> catalogue.add(new Entry("library", key, name, null))))
                .then();
    }

    private static void libraryKeys(JsonNode node, Set<String> keys) {
        if (node.isObject()) {
            if ("file".equals(node.path("type").asString("")) && node.path("key").isString()) {
                keys.add(node.path("key").asString());
            }
            node.properties().forEach(e -> libraryKeys(e.getValue(), keys));
        } else if (node.isArray()) {
            node.forEach(n -> libraryKeys(n, keys));
        }
    }

    /** A body as a bundle writes it, and what it cites. */
    private static ProjectBundle.Item write(Kind kind, String name, JsonNode body, Names names, Catalogue catalogue) {
        List<Reference> cites = new ArrayList<>();
        ObjectNode out = BundleJson.rewriteBody(body, (field, text) -> {
            Entry instanceType = instanceTypeField(field) ? catalogue.instanceTypes.get(text) : null;
            if (instanceType != null) {
                cites.add(new Reference(INSTANCE_TYPE, instanceType.id()));
                return ReferenceText.token(new Reference(INSTANCE_TYPE, instanceType.id()));
            }
            ReferenceText.cited(text, names.identifiers()).forEach(id -> cites.add(names.references().get(id)));
            return names.write(text);
        });
        return new ProjectBundle.Item(kind, name, out, cites);
    }

    // ---------------------------------------------------------------- export

    private <T> Mono<T> gated(Tenant tenant, Project project, String right, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, project.getId(), right), Mono.defer(() -> work));
    }

    @Override
    public Mono<ProjectBundle> export(Tenant tenant, Project project) {
        return gated(tenant, project, CommonActions.PROJECT_READ, catalogue(tenant, project)
                .flatMap(catalogue -> held(catalogue).flatMap(all -> this.inventory.heldByProject(tenant, project.getId())
                        .flatMap(counts -> bundle(catalogue, all, counts)))));
    }

    private Mono<ProjectBundle> bundle(Catalogue catalogue, List<Held> all, Map<String, Integer> counts) {
        Project project = catalogue.project;
        Map<String, Integer> leftOut = new TreeMap<>(counts);
        Map<String, Long> sameName = new HashMap<>();
        all.stream().filter(Held::readable).forEach(h -> sameName.merge(h.kind().id() + '/' + h.name(), 1L, Long::sum));
        List<Held> kept = new ArrayList<>();
        for (Held held : all) {
            if (!held.readable()) {
                leftOut.merge(held.kind().id() + "_not_readable", 1, Integer::sum);
            } else if (held.name() == null || held.name().isBlank()) {
                leftOut.merge(held.kind().id() + "_without_name", 1, Integer::sum);
            } else if (sameName.get(held.kind().id() + '/' + held.name()) > 1) {
                leftOut.merge(held.kind().id() + "_sharing_a_name", 1, Integer::sum);
            } else {
                kept.add(held);
                if (held.secretValues() > 0) {
                    leftOut.merge(SECRET_VALUE, held.secretValues(), Integer::sum);
                }
            }
        }
        ObjectNode description = JsonNodeFactory.instance.objectNode();
        description.put("name", project.getName());
        description.put("description", project.getDescription());
        description.set("labels", this.objectMapper.valueToTree(project.getLabels()));
        List<JsonNode> bodies = new ArrayList<>();
        // Unlike a definition's, the name of the project is content here: nested, it is rewritten like the rest.
        bodies.add(JsonNodeFactory.instance.objectNode().set("project", description));
        kept.forEach(h -> bodies.add(h.body()));
        return this.connections.findConnections(catalogue.tenant, project.getId())
                .filter(DataConnection::platformManaged).count()
                .flatMap(managed -> {
                    if (managed > 0) {
                        leftOut.put("managed_connection", managed.intValue());
                    }
                    return names(bodies, catalogue).map(names -> new ProjectBundle(ProjectBundle.FORMAT,
                            BundleJson.canonical(BundleJson.rewrite(description, (field, text) -> names.write(text))),
                            kept.stream().map(h -> write(h.kind(), h.name(), h.body(), names, catalogue)).toList(),
                            leftOut));
                });
    }

    // ---------------------------------------------------------------- plan

    /** What one change needs to be written: the identifiers its references stand for, and what it replaces. */
    private record Step(ProjectImportPlan.Change change, Map<Reference, String> ids, Held existing) {
    }

    private record Planned(ProjectImportPlan plan, List<Step> steps) {
    }

    private static InternalException invalid(String message) {
        return StandardErrorCodes.PROJECT_IMPORT_INVALID.wrapAsException(message);
    }

    private static String label(Kind kind, String name) {
        return kind.id() + '/' + name;
    }

    @Override
    public Mono<ProjectImportPlan> plan(Tenant tenant, Project target, ProjectBundle bundle, ProjectImportChoices choices) {
        return gated(tenant, target, CommonActions.PROJECT_EDIT, planned(tenant, target, bundle, choices).map(Planned::plan));
    }

    private Mono<Planned> planned(Tenant tenant, Project target, ProjectBundle bundle, ProjectImportChoices choices) {
        // The CPU of a comparison (every string of the project) is not spent on the event loop.
        return Mono.fromRunnable(() -> check(bundle)).subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> catalogue(tenant, target)))
                .flatMap(catalogue -> held(catalogue).flatMap(all -> {
                    List<JsonNode> bodies = new ArrayList<>(all.stream().map(Held::body).toList());
                    // The keys of the code files of the bundle's targets are named like those of the export.
                    return knowTargetLibraries(bundle, choices, catalogue)
                            .then(Mono.defer(() -> names(bodies, catalogue)))
                            .publishOn(Schedulers.boundedElastic())
                            .flatMap(names -> compare(catalogue, all, names, bundle, choices));
                }));
    }

    /** A code file the bundle cites is looked for among all those of the tenant, used by the target project or not. */
    private Mono<Void> knowTargetLibraries(ProjectBundle bundle, ProjectImportChoices choices, Catalogue catalogue) {
        if (bundle.items().stream().flatMap(item -> item.cites().stream()).noneMatch(r -> "library".equals(choices.inTarget(r).kind()))) {
            return Mono.empty();
        }
        return Flux.defer(() -> this.libraries.findAllMetadata(catalogue.tenant))
                .onErrorResume(InternalException.class, e -> Flux.empty())
                .doOnNext(m -> catalogue.add(new Entry("library", m.getKey(), Objects.toString(m.getFilename(), ""), null)))
                .then();
    }

    /** What is wrong with the bundle itself, whatever the project. */
    private static void check(ProjectBundle bundle) {
        if (!ProjectBundle.FORMAT.equals(bundle.format())) {
            throw invalid("format " + bundle.format() + ": this version reads " + ProjectBundle.FORMAT);
        }
        Set<String> seen = new LinkedHashSet<>();
        for (ProjectBundle.Item item : bundle.items()) {
            String label = label(item.kind(), item.name());
            if (item.name() == null || item.name().isBlank()) {
                throw invalid("an item has no name");
            }
            if (!seen.add(label)) {
                throw invalid(label + " is there twice");
            }
            if (!(item.body() instanceof ObjectNode body)) {
                throw invalid(label + ": the body is not an object");
            }
            JsonNode name = body.get("name");
            if (name != null && !item.name().equals(name.asString(null))) {
                throw invalid(label + ": the body carries another name");
            }
            for (Map.Entry<String, JsonNode> property : body.properties()) {
                if (PLATFORM_FIELDS.get(item.kind()).contains(property.getKey())) {
                    throw invalid(label + ": the platform sets " + property.getKey() + ", a bundle does not");
                }
            }
            ObjectNode copy = body.deepCopy();
            strip(item.kind(), copy);
            if (!copy.equals(body)) {
                throw invalid(label + ": a bundle carries no secret value, nor the identifier of a webhook");
            }
        }
    }

    private Mono<Planned> compare(Catalogue catalogue, List<Held> all, Names names, ProjectBundle bundle,
                                  ProjectImportChoices choices) {
        Map<String, List<Held>> existing = new HashMap<>();
        all.forEach(h -> existing.computeIfAbsent(label(h.kind(), h.name()), k -> new ArrayList<>()).add(h));
        List<Draft> drafts = new ArrayList<>();
        for (ProjectBundle.Item item : bundle.items()) {
            String label = label(item.kind(), item.name());
            List<Held> same = existing.getOrDefault(label, List.of());
            if (same.size() > 1) {
                throw invalid(label + ": the project has " + same.size() + " of this name, rename or delete the others");
            }
            Held old = same.isEmpty() ? null : same.getFirst();
            if (old != null && !old.readable()) {
                throw invalid(label + ": the project has one that you may not read");
            }
            JsonNode before = old == null ? null : write(item.kind(), item.name(), old.body(), names, catalogue).body();
            drafts.add(draft(item, choices, old, before));
        }
        Map<Reference, List<Entry>> index = new HashMap<>();
        catalogue.byId.values().forEach(e -> {
            Reference reference = catalogue.referenceOf(e);
            if (reference != null) {
                index.computeIfAbsent(reference, k -> new ArrayList<>()).add(e);
            }
        });
        catalogue.instanceTypes.values().forEach(e -> index.put(new Reference(INSTANCE_TYPE, e.id()), List.of(e)));
        Set<String> inBundle = new LinkedHashSet<>();
        drafts.forEach(d -> inBundle.add(d.label));

        Map<Reference, List<String>> citedBy = new TreeMap<>();
        Map<Reference, String> reasons = new HashMap<>();
        return Flux.fromIterable(drafts)
                .concatMap(draft -> Flux.fromIterable(draft.cites)
                        .concatMap(reference -> {
                            String cited = sibling(reference);
                            if (cited != null && inBundle.contains(cited)) {
                                draft.after_.add(cited);
                                List<Held> held = existing.getOrDefault(cited, List.of());
                                if (held.size() == 1) {
                                    draft.ids.put(reference, held.getFirst().id());
                                }
                                return Mono.empty();
                            }
                            // A connection takes a secret of its own project or of none: one bound elsewhere would be refused when written.
                            List<Entry> candidates = index.getOrDefault(reference, List.of()).stream()
                                    .filter(e -> draft.item.kind() != Kind.CONNECTION || !"secret".equals(e.kind()) || e.projectId() == null
                                            || e.projectId().equals(catalogue.project.getId()))
                                    .toList();
                            return resolve(catalogue, candidates, draft.old)
                                    .doOnNext(found -> {
                                        if (found.size() == 1) {
                                            draft.ids.put(reference, found.getFirst().id());
                                        } else if (draft.action != ProjectImportPlan.Action.UNCHANGED) {
                                            reasons.put(reference, found.isEmpty() ? "not found" : "ambiguous");
                                            citedBy.computeIfAbsent(reference, k -> new ArrayList<>()).add(draft.label);
                                        }
                                    })
                                    .then();
                        })
                        .then())
                .publishOn(Schedulers.boundedElastic())
                .then(Mono.fromSupplier(() -> {
                    List<Step> steps = order(drafts, existing.keySet()).stream()
                            .map(d -> new Step(d.change(), d.ids, d.old))
                            .toList();
                    List<ProjectImportPlan.Missing> missing = citedBy.entrySet().stream()
                            .map(e -> new ProjectImportPlan.Missing(e.getKey(), reasons.get(e.getKey()), e.getValue()))
                            .toList();
                    List<ProjectImportPlan.Change> changes = steps.stream().map(Step::change).toList();
                    return new Planned(new ProjectImportPlan(changes, missing, digest(catalogue.project, steps, missing)), steps);
                }));
    }

    private static final class Draft {
        private final ProjectBundle.Item item;
        private final String label;
        private final Held old;
        private final JsonNode before;
        private final JsonNode after;
        private final ProjectImportPlan.Action action;
        private final boolean heldBack;
        private final Set<Reference> cites = new LinkedHashSet<>();
        /** The items of the bundle this one cites. */
        private final Set<String> after_ = new LinkedHashSet<>();
        private final Map<Reference, String> ids = new LinkedHashMap<>();

        private Draft(ProjectBundle.Item item, Held old, JsonNode before, JsonNode after, boolean heldBack) {
            this.item = item;
            this.label = label(item.kind(), item.name());
            this.old = old;
            this.before = before;
            this.after = after;
            this.heldBack = heldBack;
            this.action = before == null ? ProjectImportPlan.Action.CREATE
                    : BundleJson.same(before, after) ? ProjectImportPlan.Action.UNCHANGED : ProjectImportPlan.Action.UPDATE;
        }

        private ProjectImportPlan.Change change() {
            return new ProjectImportPlan.Change(this.item.kind(), this.item.name(), this.action, this.before, this.after,
                    this.action == ProjectImportPlan.Action.UPDATE ? BundleJson.differences(this.before, this.after) : List.of(), this.heldBack);
        }
    }

    private Draft draft(ProjectBundle.Item item, ProjectImportChoices choices, Held old, JsonNode before) {
        String label = label(item.kind(), item.name());
        ObjectNode asked = (ObjectNode) item.body().deepCopy();
        asked.put("name", item.name());
        // The body in the names of the target, then as this platform reads it: defaults filled, nothing lost.
        JsonNode renamed;
        try {
            renamed = BundleJson.rewriteBody(asked, (field, text) -> {
                Markers cited = new Markers();
                return cited.written(ReferenceText.read(text, r -> cited.of(choices.inTarget(r))));
            });
        } catch (IllegalArgumentException e) {
            throw invalid(label + ": " + e.getMessage());
        }
        ObjectNode after = asRead(item.kind(), (ObjectNode) BundleJson.canonical(renamed), label);
        boolean heldBack = false;
        if (!choices.startSchedules()) {
            if (item.kind() == Kind.JOB || item.kind() == Kind.WORKFLOW) {
                JsonNode asks = after.get("schedule");
                JsonNode keeps = before != null ? before.get("schedule") : once();
                if (keeps == null) {
                    after.remove("schedule");
                } else {
                    after.set("schedule", keeps);
                }
                heldBack = asks != null && "cron".equals(asks.path("type").asString("")) && !BundleJson.same(asks, keeps);
            } else if (item.kind() == Kind.TRIGGER && Trigger.OBJECT_CREATED.equals(after.path("type").asString(""))) {
                // A sensor polls: a copy of the project would run a second time on every arriving file.
                boolean asks = after.path("enabled").asBoolean(true);
                boolean keeps = before != null && before.path("enabled").asBoolean(true);
                after.put("enabled", keeps);
                heldBack = asks && !keeps;
            }
        }
        if (before != null) {
            immutable(item.kind(), before, after, label);
        }
        Draft draft = new Draft(item, old, before, BundleJson.canonical(after), heldBack);
        BundleJson.bodyStrings(draft.after, text -> {
            try {
                ReferenceText.read(text, r -> {
                    draft.cites.add(r);
                    return "";
                });
            } catch (IllegalArgumentException e) {
                throw invalid(label + ": " + e.getMessage());
            }
        });
        return draft;
    }

    /** A field that an update of the platform refuses or ignores is refused here, before anything is written. */
    private static void immutable(Kind kind, JsonNode before, JsonNode after, String label) {
        String field = switch (kind) {
            case JOB -> "/options/type";
            case TRIGGER, CONNECTION -> "/type";
            case WORKFLOW -> "/identity_id";
        };
        if (!before.at(field).equals(after.at(field))) {
            throw invalid(label + ": " + field.substring(1).replace('/', '.') + " of an existing " + kind.id() + " cannot change");
        }
    }

    /** Identifiers that stand for references while a text or a body is read: UUIDs, so found inside any text. */
    private static final class Markers {
        private final Map<Reference, String> markers = new HashMap<>();
        private final Map<String, Reference> references = new HashMap<>();
        private ReferenceText.Identifiers identifiers;

        private String of(Reference reference) {
            return this.markers.computeIfAbsent(reference, r -> {
                String marker = String.format("00000000-bd1e-4000-8000-%012x", this.references.size());
                this.references.put(marker, r);
                this.identifiers = null;
                return marker;
            });
        }

        /** {@code text} with its references again, in place of their identifiers. */
        private String written(String text) {
            if (this.identifiers == null) {
                this.identifiers = ReferenceText.Identifiers.of(this.references.keySet());
            }
            return ReferenceText.write(text, this.identifiers, this.references);
        }
    }

    private JsonNode once() {
        return BundleJson.canonical(this.objectMapper.valueToTree(new Job()).path("schedule"));
    }

    private static Class<?> typeOf(Kind kind) {
        return switch (kind) {
            case CONNECTION -> DataConnection.class;
            case JOB -> Job.class;
            case WORKFLOW -> Workflow.class;
            case TRIGGER -> Trigger.class;
        };
    }

    /**
     * The body as this version of the platform reads it. Jackson ignores what it does not know: what does not come back
     * is refused by its path, never dropped.
     */
    private ObjectNode asRead(Kind kind, ObjectNode asked, String label) {
        Markers cited = new Markers();
        ObjectNode withIds = BundleJson.rewriteBody(asked, (field, text) -> ReferenceText.read(text, cited::of));
        ObjectNode back;
        try {
            back = this.objectMapper.valueToTree(this.objectMapper.treeToValue(withIds, typeOf(kind)));
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException e) {
            String message = Objects.toString(e.getMessage(), "");
            int newline = message.indexOf('\n');
            throw invalid(label + ": this version cannot read it: " + (newline < 0 ? message : message.substring(0, newline)));
        }
        PLATFORM_FIELDS.get(kind).forEach(back::remove);
        strip(kind, back);
        ObjectNode read = (ObjectNode) BundleJson.canonical(back);
        for (ProjectImportPlan.Field field : BundleJson.differences(withIds, read)) {
            if (field.before() != null) {
                throw invalid(label + ": this version does not understand " + field.path());
            }
        }
        return BundleJson.rewriteBody(read, (field, text) -> cited.written(text));
    }

    /** The item of the bundle a reference designates, when it designates one of the kinds a bundle holds. */
    private static String sibling(Reference reference) {
        for (Kind kind : Kind.values()) {
            if (kind.id().equals(reference.kind())) {
                return label(kind, reference.name());
            }
        }
        return null;
    }

    /**
     * The objects of the target a reference may stand for. Among several of one name, the one the item already cites
     * stays; then one of the target project wins over those of other projects. Otherwise it is ambiguous.
     */
    private Mono<List<Entry>> resolve(Catalogue catalogue, List<Entry> candidates, Held old) {
        return Flux.fromIterable(candidates)
                .filterWhen(catalogue::mayRead)
                .collectList()
                .map(readable -> {
                    if (readable.size() < 2) {
                        return readable;
                    }
                    if (old != null) {
                        Set<String> already = new LinkedHashSet<>();
                        BundleJson.bodyStrings(old.body(), text -> already.addAll(ReferenceText.cited(text, catalogue.identifiers())));
                        List<Entry> kept = readable.stream().filter(e -> already.contains(e.id())).toList();
                        if (kept.size() == 1) {
                            return kept;
                        }
                    }
                    List<Entry> own = readable.stream().filter(e -> catalogue.project.getId().equals(e.projectId())).toList();
                    return own.size() == 1 ? own : readable;
                });
    }

    /**
     * The order of writing: by kind and name, except that what an item cites and that does not exist yet is written
     * first. A cycle among items to create is refused.
     */
    private static List<Draft> order(List<Draft> drafts, Set<String> existing) {
        Map<String, Draft> byLabel = new LinkedHashMap<>();
        drafts.forEach(d -> byLabel.put(label(d.item.kind(), d.item.name()), d));
        List<Draft> out = new ArrayList<>();
        Set<String> done = new LinkedHashSet<>();
        for (Draft draft : drafts) {
            visit(draft, byLabel, existing, done, new LinkedHashSet<>(), out);
        }
        return out;
    }

    private static void visit(Draft draft, Map<String, Draft> byLabel, Set<String> existing, Set<String> done, Set<String> path, List<Draft> out) {
        String label = label(draft.item.kind(), draft.item.name());
        if (done.contains(label)) {
            return;
        }
        if (!path.add(label)) {
            throw invalid("items to create cite one another, none can be written first: " + String.join(" -> ", path) + " -> " + label);
        }
        for (String cited : draft.after_) {
            if (!existing.contains(cited)) {
                visit(byLabel.get(cited), byLabel, existing, done, path, out);
            }
        }
        path.remove(label);
        done.add(label);
        out.add(draft);
    }

    /** Of what would be written, of what it replaces, and of the objects the references stand for. */
    private String digest(Project target, List<Step> steps, List<ProjectImportPlan.Missing> missing) {
        ArrayNode all = JsonNodeFactory.instance.arrayNode();
        all.add(target.getId());
        for (Step step : steps) {
            ProjectImportPlan.Change change = step.change();
            ObjectNode node = all.addObject();
            node.put("kind", change.kind().id());
            node.put("name", change.name());
            node.put("action", change.action().name());
            node.set("before", change.before());
            node.set("after", change.after());
            ObjectNode ids = node.putObject("ids");
            new TreeMap<>(step.ids()).forEach((reference, id) -> ids.put(ReferenceText.token(reference), id));
        }
        missing.forEach(m -> all.add(ReferenceText.token(m.reference()) + ' ' + m.reason()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(this.objectMapper.writeValueAsString(all).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- apply

    @Override
    public Mono<ProjectImportResult> apply(Tenant tenant, Project target, ProjectBundle bundle, ProjectImportChoices choices,
                                           String expectedDigest) {
        return gated(tenant, target, CommonActions.PROJECT_EDIT, planned(tenant, target, bundle, choices).flatMap(planned -> {
            if (!planned.plan().digest().equals(expectedDigest)) {
                return Mono.error(StandardErrorCodes.PROJECT_IMPORT_CHANGED.conflict());
            }
            if (!planned.plan().applicable()) {
                return Mono.error(StandardErrorCodes.PROJECT_IMPORT_MISSING.conflict(planned.plan().missing().stream()
                        .map(m -> ReferenceText.token(m.reference()) + ' ' + m.reason()).toList()));
            }
            Map<String, String> written = new HashMap<>();
            boolean[] stopped = {false};
            return Flux.fromIterable(planned.steps())
                    .concatMap(step -> {
                        ProjectImportPlan.Change change = step.change();
                        if (stopped[0]) {
                            return Mono.just(new ProjectImportResult.Item(change.kind(), change.name(),
                                    ProjectImportResult.Outcome.NOT_REACHED, null, null));
                        }
                        if (change.action() == ProjectImportPlan.Action.UNCHANGED) {
                            return Mono.just(new ProjectImportResult.Item(change.kind(), change.name(),
                                    ProjectImportResult.Outcome.UNCHANGED, step.existing().id(), null));
                        }
                        return Mono.defer(() -> write(tenant, target, step, written))
                                .map(id -> {
                                    written.put(label(change.kind(), change.name()), id);
                                    return new ProjectImportResult.Item(change.kind(), change.name(),
                                            change.action() == ProjectImportPlan.Action.CREATE ? ProjectImportResult.Outcome.CREATED
                                                    : ProjectImportResult.Outcome.UPDATED, id, null);
                                })
                                .onErrorResume(e -> {
                                    stopped[0] = true;
                                    return Mono.just(new ProjectImportResult.Item(change.kind(), change.name(),
                                            ProjectImportResult.Outcome.REFUSED, null, refusal(e)));
                                });
                    })
                    .collectList()
                    .map(ProjectImportResult::new);
        }));
    }

    private static String refusal(Throwable e) {
        if (e instanceof InternalException internal && internal.getError() != null) {
            return internal.getError().getCode() + ": " + internal.getError().getMessage();
        }
        org.slf4j.LoggerFactory.getLogger(ProjectBundleManager.class).error("Import of a project: a write failed", e);
        return "UNEXPECTED_ERROR: the platform could not write it";
    }

    /** One item through the apply by name of its kind; the identifier of the object written. */
    private Mono<String> write(Tenant tenant, Project target, Step step, Map<String, String> written) {
        ProjectImportPlan.Change change = step.change();
        ObjectNode body = BundleJson.rewriteBody(change.after(), (field, text) -> ReferenceText.read(text, reference -> {
            String id = step.ids().get(reference);
            String cited = sibling(reference);
            if (id == null && cited != null) {
                id = written.get(cited);
            }
            return Objects.requireNonNull(id, "unresolved " + reference);
        }));
        if (step.existing() != null) {
            keepSecrets(step.existing().full(), body);
        }
        String name = change.name();
        return switch (change.kind()) {
            case CONNECTION -> this.apply.applyConnection(tenant, target, name, read(body, DataConnection.class))
                    .map(a -> a.value().getId());
            case JOB -> read(body, Job.class).flatMap(job -> asOwner(job))
                    .flatMap(job -> this.apply.applyJob(tenant, target, name, Mono.just(job))).map(a -> a.value().getId());
            case WORKFLOW -> this.apply.applyWorkflow(tenant, target, name, read(body, Workflow.class)).map(a -> a.value().getId());
            case TRIGGER -> this.apply.applyTrigger(tenant, target, name, read(body, Trigger.class)).map(a -> a.value().getId());
        };
    }

    private <T> Mono<T> read(ObjectNode body, Class<T> type) {
        return Mono.fromSupplier(() -> this.objectMapper.treeToValue(body, type));
    }

    /** A machine token names the owner of the job it creates, and may only name itself. */
    private static Mono<Job> asOwner(Job job) {
        return ReactiveSecurityContextHolder.getContext()
                .map(context -> {
                    if (context.getAuthentication() instanceof InternalAuthentication authentication
                            && graal.systems.core.AuthenticationType.CLIENT.equals(authentication.getType())) {
                        job.setOwner(AbstractRbacService.principalIdOf(authentication));
                    }
                    return job;
                })
                .defaultIfEmpty(job);
    }
}
