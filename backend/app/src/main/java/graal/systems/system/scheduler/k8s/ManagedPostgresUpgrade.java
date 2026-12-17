package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;

import graal.systems.system.StandardErrorCodes;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * La montée de MAJEURE d'une base PostgreSQL gérée (ADR 0100, addendum « montée de majeure »), par copie logique vers un
 * nouveau répertoire du MÊME volume.
 *
 * <p>Pourquoi pas {@code pg_upgrade} : une image officielle ne porte que les binaires de SA majeure, et aucune image
 * portant les deux n'est publiée par l'exploitant. Pourquoi pas un second volume : le Role du client ne donne pas
 * {@code create persistentvolumeclaims}, et un StatefulSet ne change pas son {@code volumeClaimTemplates}. Reste une copie
 * LOGIQUE ({@code pg_dumpall}) dans un pod éphémère à deux serveurs :</p>
 * <ol>
 *   <li>le serveur de l'ANCIENNE majeure (image du StatefulSet, conteneur d'initialisation « sidecar ») ouvre l'ancien
 *   répertoire {@code pgdata}, sans réseau : un socket Unix dans un {@code emptyDir} du pod, aucun autre client ;</li>
 *   <li>le conteneur {@code copy} (image de la NOUVELLE majeure) initialise {@code pgdata<N>}, en démarre un second
 *   serveur sur un autre socket, rejoue {@code pg_dumpall} dedans, COMPARE (rôles, objets par genre, nombre de lignes de
 *   chaque table) puis arrête le serveur proprement ;</li>
 *   <li>seulement alors graal-api bascule le StatefulSet (image et {@code PGDATA}). L'ancien répertoire n'a jamais été
 *   modifié : le retour arrière est la remise de l'ancienne image et de l'ancien {@code PGDATA}, tant qu'il est gardé.</li>
 * </ol>
 */
final class ManagedPostgresUpgrade {

    /** Cible de la montée en cours, majeure ({@code 18}). */
    static final String TARGET = "graal.systems/upgrade-target";
    /** Majeure d'origine. */
    static final String FROM = "graal.systems/upgrade-from";
    /** {@code stopping}, {@code copying} ou {@code failed} ; absent hors montée. */
    static final String PHASE = "graal.systems/upgrade-phase";
    /** Après la bascule : de quoi revenir en arrière (image et répertoire d'avant). */
    static final String PREVIOUS_IMAGE = "graal.systems/previous-image";
    static final String PREVIOUS_PGDATA = "graal.systems/previous-pgdata";
    static final String UPGRADED_FROM = "graal.systems/upgraded-from";

    static final String STOPPING = "stopping";
    static final String COPYING = "copying";
    static final String FAILED = "failed";

    static final String DATA_MOUNT = "/var/lib/postgresql/data";
    static final String BASE_PGDATA = DATA_MOUNT + "/pgdata";
    static final String SOCKETS = "/sock";

    private static final Pattern MAJOR = Pattern.compile("^(\\d{1,2})(?:[.\\-].*)?$");

    private ManagedPostgresUpgrade() {
    }

    /** {@code 17} de {@code .../postgres:17} ou {@code postgres:17.4-alpine@sha256:...} ; {@code null} si le tag n'est pas une majeure. */
    static Integer majorOf(String image) {
        if (image == null) {
            return null;
        }
        String tag = KubernetesManagedDatabaseSchedulerAdapter.versionOf(image);
        if (tag == null) {
            return null;
        }
        Matcher m = MAJOR.matcher(tag);
        return m.matches() ? Integer.valueOf(m.group(1)) : null;
    }

    /** Le répertoire des données d'une majeure : {@code pgdata} pour la première base, {@code pgdata<N>} pour une copie. */
    static String pgdataOf(int major) {
        return BASE_PGDATA + major;
    }

    static String jobName(String statefulSetName, int target) {
        return statefulSetName + "-upgrade-" + target;
    }

    static String claimName(String statefulSetName) {
        return "data-" + statefulSetName + "-0";
    }

    /** Le {@code PGDATA} du conteneur {@code database}, {@code null} si absent. */
    static String pgdataOf(StatefulSet statefulSet) {
        if (statefulSet.getSpec() == null || statefulSet.getSpec().getTemplate() == null || statefulSet.getSpec().getTemplate().getSpec() == null) {
            return null;
        }
        return statefulSet.getSpec().getTemplate().getSpec().getContainers().stream()
                .filter(c -> "database".equals(c.getName())).findFirst()
                .flatMap(c -> c.getEnv() == null ? java.util.Optional.<EnvVar>empty() : c.getEnv().stream().filter(e -> "PGDATA".equals(e.getName())).findFirst())
                .map(EnvVar::getValue).orElse(null);
    }

    /**
     * Le Job de copie, dans le namespace du client, PSA restricted, sans ServiceAccount ni jeton, sans réseau (aucun port ni
     * Service : le pod porte {@code app=<nom>-upgrade}, que la NetworkPolicy de la base ne laisse joindre à personne).
     *
     * @param fromImage image du StatefulSet (ancienne majeure) ; {@code toImage} : la nouvelle
     * @param cpuMilli  et {@code memoryMi} : la moitié du type d'instance de la base pour chacun des deux serveurs
     */
    static Job job(String statefulSetName, String namespace, Map<String, String> labels, int from, int target, String fromImage,
                   String toImage, String adminUser, long cpuMilli, long memoryMi, long deadlineSeconds, long ttlSeconds) {
        String name = jobName(statefulSetName, target);
        Map<String, String> podLabels = new java.util.LinkedHashMap<>(labels);
        podLabels.put("app", statefulSetName + "-upgrade");
        Map<String, Quantity> resources = Map.of("cpu", new Quantity(cpuMilli + "m"), "memory", new Quantity(memoryMi + "Mi"));
        List<EnvVar> env = List.of(
                env("FROM", Integer.toString(from)), env("TARGET", Integer.toString(target)), env("ADMIN", adminUser),
                env("OLD", BASE_PGDATA), env("NEW", pgdataOf(target)), env("DATA", DATA_MOUNT), env("SOCK", SOCKETS),
                env("INITDB_ARGS", KubernetesManagedDatabaseSchedulerAdapter.PG_INITDB_ARGS));
        Container precheck = base("precheck", toImage, resources).withCommand("/bin/bash", "-c", PRECHECK).withEnv(env).build();
        // Serveur de l'ancienne majeure : init container « sidecar » (reste vivant pendant la copie, arrêté à la fin du pod).
        Container oldServer = base("old-server", fromImage, resources)
                .withRestartPolicy("Always")
                .withCommand("/bin/bash", "-c", OLD_SERVER)
                .withEnv(env)
                .withNewStartupProbe().withNewExec().withCommand("/bin/bash", "-c", "pg_isready -q -h \"$SOCK/old\"").endExec()
                .withPeriodSeconds(5).withFailureThreshold(720).endStartupProbe()
                .build();
        Container copy = base("copy", toImage, resources).withCommand("/bin/bash", "-c", COPY).withEnv(env).build();
        return new JobBuilder()
                .withNewMetadata().withName(name).withNamespace(namespace).withLabels(labels)
                .addToAnnotations(FROM, Integer.toString(from)).addToAnnotations(TARGET, Integer.toString(target)).endMetadata()
                .withNewSpec()
                .withBackoffLimit(0)
                .withCompletions(1).withParallelism(1)
                .withActiveDeadlineSeconds(deadlineSeconds)
                .withTtlSecondsAfterFinished((int) Math.min(ttlSeconds, Integer.MAX_VALUE))
                .withNewTemplate()
                .withNewMetadata().withLabels(podLabels).endMetadata()
                .withNewSpec()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .withEnableServiceLinks(false)
                .withTerminationGracePeriodSeconds(120L)
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(999L).withRunAsGroup(999L).withFsGroup(999L)
                // Comme le StatefulSet : sans OnRootMismatch, le kubelet rend TOUT le volume lisible et inscriptible par le
                // groupe, et PostgreSQL refuse alors de démarrer sur son répertoire (« invalid permissions », 0700 attendu).
                .withFsGroupChangePolicy("OnRootMismatch")
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewVolume().withName("data").withNewPersistentVolumeClaim().withClaimName(claimName(statefulSetName)).endPersistentVolumeClaim().endVolume()
                .addNewVolume().withName("sock").withNewEmptyDir().withSizeLimit(new Quantity("64Mi")).endEmptyDir().endVolume()
                .addNewVolume().withName("tmp").withNewEmptyDir().withSizeLimit(new Quantity("1Gi")).endEmptyDir().endVolume()
                .withInitContainers(precheck, oldServer)
                .withContainers(copy)
                .endSpec().endTemplate().endSpec()
                .build();
    }

    private static EnvVar env(String name, String value) {
        return new EnvVar(name, value, null);
    }

    private static ContainerBuilder base(String name, String image, Map<String, Quantity> resources) {
        return new ContainerBuilder().withName(name).withImage(image).withImagePullPolicy("IfNotPresent")
                .withNewSecurityContext().withAllowPrivilegeEscalation(false).withReadOnlyRootFilesystem(true).withRunAsNonRoot(true)
                .withRunAsUser(999L).withNewCapabilities().addToDrop("ALL").endCapabilities()
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .withNewResources().withRequests(resources).withLimits(resources).endResources()
                .addNewVolumeMount().withName("data").withMountPath(DATA_MOUNT).endVolumeMount()
                .addNewVolumeMount().withName("sock").withMountPath(SOCKETS).endVolumeMount()
                .addNewVolumeMount().withName("tmp").withMountPath("/tmp").endVolumeMount();
    }

    /**
     * Avant tout geste : la source est bien de la majeure annoncée, la place suffit (le nouveau répertoire côtoie l'ancien
     * sur le même volume), un {@code pgdata<N>} d'un essai interrompu (repéré par SON marqueur) est retiré — jamais un
     * répertoire qui n'est pas le nôtre.
     */
    static final String PRECHECK = """
            set -Eeuo pipefail
            mark="$DATA/.graal-upgrade-$TARGET"
            [ -f "$OLD/PG_VERSION" ] || { echo "precheck: $OLD/PG_VERSION is absent"; exit 1; }
            [ "$(cat "$OLD/PG_VERSION")" = "$FROM" ] || { echo "precheck: the data directory is major $(cat "$OLD/PG_VERSION"), not $FROM"; exit 1; }
            if [ -e "$mark.ok" ]; then echo "precheck: the copy to $NEW is already done"; exit 0; fi
            if [ -e "$NEW" ]; then
              if [ -e "$mark.partial" ]; then echo "precheck: removing the unfinished copy $NEW"; rm -rf "$NEW";
              else echo "precheck: $NEW exists and is not a copy of ours, refusing"; exit 1; fi
            fi
            used=$(du -sk "$OLD" | cut -f1)
            avail=$(df -Pk "$DATA" | awk 'NR==2{print $4}')
            echo "precheck: data ${used} KiB, free ${avail} KiB"
            [ "$avail" -ge "$used" ] || { echo "precheck: not enough free space on the volume for a second copy (need at least ${used} KiB)"; exit 1; }
            # Nothing runs on this volume (graal-api checked that no pod of the database is left): a postmaster.pid left by a
            # crash would name a process number that means something else in this pod and stop the old server from starting.
            rm -f "$OLD/postmaster.pid"
            mkdir -p "$SOCK/old" "$SOCK/new"
            printf 'local all all trust\\n' > "$SOCK/hba.conf"
            : > "$mark.partial"
            """;

    /** Le serveur de l'ancienne majeure : socket Unix du pod seulement ({@code listen_addresses} vide), jamais le réseau. */
    static final String OLD_SERVER = """
            set -Eeuo pipefail
            exec postgres -D "$OLD" -c listen_addresses= -c unix_socket_directories="$SOCK/old" -c hba_file="$SOCK/hba.conf"
            """;

    /** La copie, la vérification et l'arrêt propre du nouveau serveur. Le marqueur {@code .ok} ne naît qu'à la toute fin. */
    static final String COPY = """
            set -Eeuo pipefail
            mark="$DATA/.graal-upgrade-$TARGET"
            if [ -e "$mark.ok" ]; then echo "copy: already done"; exit 0; fi
            old() { psql -X -At -h "$SOCK/old" -U "$ADMIN" "$@"; }
            new() { psql -X -At -h "$SOCK/new" -U "$ADMIN" "$@"; }
            IFS='|' read -r enc coll ctype <<<"$(old -d template1 -c "select pg_encoding_to_char(encoding), datcollate, datctype from pg_database where datname='template1'")"
            echo "copy: source major $FROM, encoding $enc, collation $coll, ctype $ctype"
            # scram needs a superuser password at initdb: a throwaway one, replaced by the source's hash when the dump is replayed.
            head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \\n' > /tmp/initdb.pw
            initdb -D "$NEW" -U "$ADMIN" --pwfile=/tmp/initdb.pw --encoding="$enc" --lc-collate="$coll" --lc-ctype="$ctype" --locale-provider=libc $INITDB_ARGS
            rm -f /tmp/initdb.pw
            pg_ctl -D "$NEW" -w -t 600 -l /tmp/new-server.log \\
              -o "-c listen_addresses= -c unix_socket_directories=$SOCK/new -c hba_file=$SOCK/hba.conf -c synchronous_commit=off" start
            pg_dumpall -h "$SOCK/old" -U "$ADMIN" | psql -X -q -h "$SOCK/new" -U "$ADMIN" -d postgres 2>/tmp/restore.err >/dev/null
            # The bootstrap superuser exists in the new cluster: its CREATE ROLE fails and the ALTER ROLE that follows sets it up.
            # Anything else is a real failure.
            if grep -F ERROR /tmp/restore.err | grep -vF "role \\"$ADMIN\\" already exists"; then
              echo "copy: the restore reported errors above"; exit 1
            fi
            summary() {
              "$1" -d postgres -c "select 'role ' || rolname || ' super=' || rolsuper || ' login=' || rolcanlogin from pg_roles where rolname !~ '^pg_' order by 1"
              for db in $("$1" -d postgres -c "select datname from pg_database where not datistemplate and datallowconn order by 1"); do
                echo "== $db"
                "$1" -d "$db" -c "select 'kind ' || c.relkind::text || ' ' || count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname <> 'information_schema' and n.nspname !~ '^pg_' group by c.relkind order by 1"
                "$1" -d "$db" <<'SQL'
            select format('select %L || '' '' || count(*) from %I.%I', n.nspname || '.' || c.relname, n.nspname, c.relname)
              from pg_class c join pg_namespace n on n.oid = c.relnamespace
             where c.relkind in ('r', 'p', 'm') and n.nspname <> 'information_schema' and n.nspname !~ '^pg_' order by n.nspname, c.relname
            \\gexec
            SQL
              done
            }
            summary old > /tmp/old.summary
            summary new > /tmp/new.summary
            if ! diff -u /tmp/old.summary /tmp/new.summary; then echo "copy: the copy differs from the source (diff above)"; exit 1; fi
            echo "copy: verified, $(wc -l < /tmp/new.summary) lines of summary identical"
            vacuumdb -h "$SOCK/new" -U "$ADMIN" --all --analyze-only
            pg_ctl -D "$NEW" -m fast -w -t 600 stop
            mv "$mark.partial" "$mark.ok"
            echo "copy: done, major $TARGET in $NEW, major $FROM kept in $OLD"
            """;

    // --- la machine à états, portée par les annotations du StatefulSet (rien en base : graal-api peut redémarrer) ----------

    /** Rendus par {@link #advance}. */
    static final String SWITCHED = "switched";

    /**
     * Un pas de la montée, IDEMPOTENT : chaque appel relit l'état du cluster et fait le pas suivant.
     * {@code stopping} (0 réplique demandée, on attend la fin du pod) puis {@code copying} (Job) puis la bascule
     * ({@code switched}) ; {@code failed} garde l'ancienne base intacte, à l'arrêt, et un appel NON {@code resume} relance.
     *
     * @param resume {@code true} pour un suivi (jamais de nouveau départ, jamais de relance, « déjà à la cible » = terminé) ;
     *               {@code false} pour la demande de l'utilisateur (refus 409 nommé s'il n'y a rien à monter)
     */
    static String advance(KubernetesClient client, String namespace, String dataWarehouseId, Map<String, String> labels, String toImage,
                          int target, boolean resume, long deadlineSeconds, long ttlSeconds) {
        List<StatefulSet> sets = client.apps().statefulSets().inNamespace(namespace).withLabels(labels).list().getItems();
        if (sets.isEmpty()) {
            throw StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouseId);
        }
        StatefulSet sts = sets.get(0);
        String name = sts.getMetadata().getName();
        Map<String, String> annotations = sts.getMetadata().getAnnotations() == null ? Map.of() : sts.getMetadata().getAnnotations();
        Container database = databaseContainer(sts);
        if (database == null) {
            throw refused(dataWarehouseId, "the StatefulSet has no database container");
        }
        Integer current = majorOf(database.getImage());
        String phase = annotations.get(PHASE);
        var resource = client.apps().statefulSets().inNamespace(namespace).withName(name);
        if (phase == null) {
            if (current == null) {
                throw refused(dataWarehouseId, "the major of the running image " + database.getImage() + " is not readable from its tag");
            }
            if (current >= target) {
                if (resume && annotations.containsKey(UPGRADED_FROM)) {
                    return SWITCHED;
                }
                throw refused(dataWarehouseId, "already at major " + current + " (target " + target + ")");
            }
            if (resume) {
                return SWITCHED;
            }
            if (current < target - 10) {
                throw refused(dataWarehouseId, "major " + current + " to " + target + " is not a supported jump");
            }
            KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(resource, s -> {
                Map<String, String> a = annotationsOf(s);
                a.put(FROM, Integer.toString(current));
                a.put(TARGET, Integer.toString(target));
                a.put(PHASE, STOPPING);
                a.put(PREVIOUS_IMAGE, database.getImage());
                a.put(PREVIOUS_PGDATA, pgdataOrDefault(sts));
                s.getSpec().setReplicas(0);
                return s;
            });
            return STOPPING;
        }
        if (!Integer.toString(target).equals(annotations.get(TARGET))) {
            throw refused(dataWarehouseId, "an upgrade to major " + annotations.get(TARGET) + " is in progress");
        }
        int from = Integer.parseInt(annotations.get(FROM));
        switch (phase) {
            case STOPPING -> {
                if (!client.pods().inNamespace(namespace).withLabel("app", name).list().getItems().isEmpty()) {
                    return STOPPING;
                }
                limits(database);
                try {
                    client.batch().v1().jobs().inNamespace(namespace).resource(job(name, namespace, labels, from, target,
                            annotations.getOrDefault(PREVIOUS_IMAGE, database.getImage()), toImage, "postgres", cpuMilliOf(database) / 2,
                            memoryMiOf(database) / 2, deadlineSeconds, ttlSeconds)).create();
                } catch (KubernetesClientException e) {
                    if (e.getCode() != 409) {
                        throw e;
                    }
                }
                setPhase(resource, COPYING);
                return COPYING;
            }
            case COPYING -> {
                Job job = client.batch().v1().jobs().inNamespace(namespace).withName(jobName(name, target)).get();
                if (job == null) {
                    setPhase(resource, FAILED);
                    return FAILED;
                }
                int succeeded = job.getStatus() == null || job.getStatus().getSucceeded() == null ? 0 : job.getStatus().getSucceeded();
                int failed = job.getStatus() == null || job.getStatus().getFailed() == null ? 0 : job.getStatus().getFailed();
                if (succeeded > 0) {
                    switchOver(resource, toImage, from, target);
                    return SWITCHED;
                }
                if (failed > 0) {
                    setPhase(resource, FAILED);
                    return FAILED;
                }
                return COPYING;
            }
            default -> {
                if (resume) {
                    return FAILED;
                }
                // Une relance : le Job raté part (ses pods avec), la copie repart de zéro (son répertoire partiel est retiré).
                client.batch().v1().jobs().inNamespace(namespace).withName(jobName(name, target))
                        .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
                setPhase(resource, STOPPING);
                return STOPPING;
            }
        }
    }

    /**
     * La bascule : image (les deux conteneurs) et {@code PGDATA} du nouveau répertoire, UNE réplique. L'ancien répertoire n'est
     * pas touché ; de quoi revenir en arrière reste en annotation.
     */
    private static void switchOver(io.fabric8.kubernetes.client.dsl.Resource<StatefulSet> resource, String toImage, int from, int target) {
        KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(resource, s -> {
            for (Container c : s.getSpec().getTemplate().getSpec().getContainers()) {
                c.setImage(toImage);
                if ("database".equals(c.getName())) {
                    List<EnvVar> env = c.getEnv() == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(c.getEnv());
                    env.removeIf(e -> "PGDATA".equals(e.getName()));
                    env.add(new EnvVar("PGDATA", pgdataOf(target), null));
                    c.setEnv(env);
                }
            }
            Map<String, String> a = annotationsOf(s);
            a.remove(PHASE);
            a.remove(TARGET);
            a.remove(FROM);
            a.put(UPGRADED_FROM, Integer.toString(from));
            s.getSpec().setReplicas(1);
            return s;
        });
    }

    private static void setPhase(io.fabric8.kubernetes.client.dsl.Resource<StatefulSet> resource, String phase) {
        KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(resource, s -> {
            annotationsOf(s).put(PHASE, phase);
            return s;
        });
    }

    /**
     * Abandonne une montée RATÉE (le {@code start} d'une base qui n'a pas fini sa copie) : les annotations et le Job partent,
     * la base repart sur l'ancienne image et l'ancien répertoire, jamais modifiés. Refuse (409) une montée en cours.
     */
    static void abandonIfFailed(KubernetesClient client, String namespace, String dataWarehouseId, Map<String, String> labels) {
        for (StatefulSet sts : client.apps().statefulSets().inNamespace(namespace).withLabels(labels).list().getItems()) {
            Map<String, String> annotations = sts.getMetadata().getAnnotations();
            String phase = annotations == null ? null : annotations.get(PHASE);
            if (phase == null) {
                continue;
            }
            if (!FAILED.equals(phase)) {
                throw StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(dataWarehouseId, "an upgrade is in progress (" + phase + ")");
            }
            String name = sts.getMetadata().getName();
            if (annotations.get(TARGET) != null) {
                client.batch().v1().jobs().inNamespace(namespace).withName(jobName(name, Integer.parseInt(annotations.get(TARGET))))
                        .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
            }
            KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(client.apps().statefulSets().inNamespace(namespace).withName(name), s -> {
                Map<String, String> a = annotationsOf(s);
                a.remove(PHASE);
                a.remove(TARGET);
                a.remove(FROM);
                a.remove(PREVIOUS_IMAGE);
                a.remove(PREVIOUS_PGDATA);
                return s;
            });
        }
    }

    /** {@code starting} tant que la montée travaille, {@code failed} si elle a échoué ; {@code null} hors montée. */
    static String statusOf(StatefulSet sts) {
        String phase = sts.getMetadata() == null || sts.getMetadata().getAnnotations() == null ? null : sts.getMetadata().getAnnotations().get(PHASE);
        if (phase == null) {
            return null;
        }
        return FAILED.equals(phase) ? "failed" : "starting";
    }

    private static Map<String, String> annotationsOf(StatefulSet s) {
        Map<String, String> a = s.getMetadata().getAnnotations() == null ? new HashMap<>() : new HashMap<>(s.getMetadata().getAnnotations());
        s.getMetadata().setAnnotations(a);
        return a;
    }

    private static Container databaseContainer(StatefulSet sts) {
        if (sts.getSpec() == null || sts.getSpec().getTemplate() == null || sts.getSpec().getTemplate().getSpec() == null) {
            return null;
        }
        return sts.getSpec().getTemplate().getSpec().getContainers().stream().filter(c -> "database".equals(c.getName())).findFirst().orElse(null);
    }

    private static String pgdataOrDefault(StatefulSet sts) {
        String pgdata = pgdataOf(sts);
        return pgdata == null ? BASE_PGDATA : pgdata;
    }

    private static void limits(Container database) {
        if (database.getResources() == null || database.getResources().getLimits() == null) {
            throw new IllegalStateException("the database container has no resource limits");
        }
    }

    /** La moitié (appelant) du processeur de la base, en milli-cœurs, au moins 250. */
    static long cpuMilliOf(Container database) {
        Quantity q = database.getResources().getLimits().get("cpu");
        long milli = q == null ? 1000 : q.getNumericalAmount().multiply(java.math.BigDecimal.valueOf(1000)).longValue();
        return Math.max(500, milli);
    }

    /** La mémoire de la base, en Mi, au moins 512. */
    static long memoryMiOf(Container database) {
        Quantity q = database.getResources().getLimits().get("memory");
        long mi = q == null ? 1024 : q.getNumericalAmount().longValue() / (1024 * 1024);
        return Math.max(512, mi);
    }

    private static graal.systems.core.ConflictException refused(String dataWarehouseId, String reason) {
        return StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(dataWarehouseId, reason);
    }
}
