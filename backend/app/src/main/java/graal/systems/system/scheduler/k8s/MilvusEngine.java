package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStoreEndpoint;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStorePort;
import graal.systems.system.adapter.DataStoreEngine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Milvus 2.5 STANDALONE (Apache 2.0), magasin géré de vecteurs (ADR 0120, lot 8) : UNE réplique (la politique et la
 * capacité imposent max = 1), etcd EMBARQUÉ (écoute sur la boucle locale du pod) et stockage LOCAL sur le volume ; le
 * mode distribué (etcd ×3, stockage objet, file de messages) est hors v1.
 *
 * <p>Authentification ({@code common.security.authorizationEnabled}) : {@code root} = administration (mot de passe
 * tiré par graal-api, {@code common.security.defaultRootPassword}, appliqué au PREMIER démarrage ; secret TENU, remis à
 * personne), {@code graal_rw} (privilèges {@code DatabaseAdmin} + {@code CollectionAdmin} : créer, écrire, supprimer des
 * collections ; secret tenu) et {@code graal_ro} ({@code DatabaseReadOnly} + {@code CollectionReadOnly} ; secret tenu,
 * {@code /datastore/read}), posés et réalignés par le conteneur {@code accounts} (REST v2, curl de l'image). TLS à sens unique
 * ({@code tlsMode 1}) sur le certificat du magasin, gRPC 19530 et REST v2 sur un port DISTINCT, 19560 (sur le port
 * partagé, Milvus 2.5 refuse tout TLS : « tls mode must be 0 »).</p>
 *
 * <p><b>Non-root, mais avec le groupe 0</b> : l'image officielle tourne en root, et ses dossiers {@code /milvus/lib} et
 * {@code /milvus/configs} sont {@code drwxrwxr--} (root:root) — un uid quelconque ne les traverse pas
 * (« exec: milvus: Permission denied », mesuré). Le pod tourne en uid/gid 1000 avec le groupe SUPPLÉMENTAIRE 0
 * ({@code supplementalGroups: [0]}) : compatible PSA restricted (runAsNonRoot, capacités retirées, seccomp
 * RuntimeDefault, racine en lecture seule). Kyverno, à la lecture des politiques de la plateforme
 * de l'exploitant (2026-11-16) : aucune règle ne porte sur
 * {@code supplementalGroups} ({@code tenant-guardrails} : images Harbor, privileged, espaces de l'hôte) ; pas encore
 * créé sur dev. Une image dérivée sans ce groupe est l'alternative (ADR 0120 §3).</p>
 *
 * <p><b>Inspection : 501</b> {@code datastore.milvus.inspect} — mesuré : avec etcd embarqué et l'authentification, la
 * liste des collections d'un compte autre que root échoue (« etcdserver: invalid auth token », le jeton gRPC de
 * l'appelant part vers l'etcd embarqué) ; décrire et interroger une collection NOMMÉE marchent.</p>
 *
 * <p>Mesuré le 2026-11-14 sous Docker, {@code milvusdb/milvus:v2.5.18}, uid 1000 + groupe 0, racine en lecture seule,
 * toutes capacités retirées, seccomp par défaut : démarrage, REST TLS sur 19560 (clair refusé), {@code root:Milvus}
 * refusé, le mot de passe tiré accepté, conteneur {@code accounts} idempotent, {@code graal_ro} refusé en création et
 * en insertion, {@code graal_rw} crée et insère.</p>
 */
@Component
public class MilvusEngine implements DataStoreEngine {

    public static final int GRPC_PORT = 19530;
    public static final int REST_PORT = 19560;
    public static final int METRICS_PORT = 9091;
    static final String ADMIN_USER = "root";
    static final String WRITE_USER = "graal_rw";
    static final String READ_USER = "graal_ro";

    /** Le démarrage : la configuration de l'etcd embarqué (boucle locale du pod seulement) sous /tmp, puis Milvus standalone. */
    static final String START_SCRIPT = String.join("\n",
            "set -eu",
            "cat > /tmp/embedEtcd.yaml <<EOF",
            "listen-client-urls: http://127.0.0.1:2379",
            "advertise-client-urls: http://127.0.0.1:2379",
            "quota-backend-bytes: 4294967296",
            "auto-compaction-mode: revision",
            "auto-compaction-retention: \"1000\"",
            "EOF",
            "exec milvus run standalone");

    /**
     * Le conteneur {@code accounts} : sur la boucle locale du pod (REST v2 en TLS, certificat épinglé, nom du Service
     * résolu vers 127.0.0.1), crée {@code graal_rw} et {@code graal_ro} s'ils manquent, leurs rôles et privilèges, puis
     * attend. Idempotent, ne sort jamais en erreur ; mots de passe alphanumériques lus des variables.
     */
    static final String ACCOUNTS_SCRIPT = String.join("\n",
            "set -u",
            "trap 'exit 0' TERM INT",
            "api() {",
            "  curl -sS --fail-with-body --max-time 10 --cacert \"$GRAAL_TLS/tls.crt\" --resolve \"$GRAAL_HOST:$GRAAL_HTTP_PORT:127.0.0.1\" \\",
            "    -H 'Content-Type: application/json' -H \"Authorization: Bearer root:$GRAAL_ROOT_PASSWORD\" \\",
            "    -d \"$2\" \"https://$GRAAL_HOST:$GRAAL_HTTP_PORT/v2/vectordb/$1\"",
            "}",
            "ok() { case \"$1\" in *'\"code\":0'*) return 0 ;; *) return 1 ;; esac; }",
            "user() {",
            "  out=$(api users/list '{}') || return 1",
            "  case \"$out\" in *\"\\\"$1\\\"\"*) return 0 ;; esac",
            "  ok \"$(api users/create \"{\\\"userName\\\":\\\"$1\\\",\\\"password\\\":\\\"$2\\\"}\")\"",
            "}",
            "role() {",
            "  out=$(api roles/list '{}') || return 1",
            "  case \"$out\" in *\"\\\"$1\\\"\"*) ;; *) ok \"$(api roles/create \"{\\\"roleName\\\":\\\"$1\\\"}\")\" || return 1 ;; esac",
            "  for p in $2; do",
            "    ok \"$(api roles/grant_privilege_v2 \"{\\\"roleName\\\":\\\"$1\\\",\\\"privilege\\\":\\\"$p\\\",\\\"dbName\\\":\\\"*\\\",\\\"collectionName\\\":\\\"*\\\"}\")\" || return 1",
            "  done",
            "  ok \"$(api users/grant_role \"{\\\"userName\\\":\\\"$1\\\",\\\"roleName\\\":\\\"$1\\\"}\")\"",
            "}",
            "reconcile() {",
            "  ok \"$(api collections/list '{}')\" || return 1",
            "  user " + WRITE_USER + " \"$GRAAL_RW_PASSWORD\" && user " + READ_USER + " \"$GRAAL_RO_PASSWORD\" \\",
            "    && role " + WRITE_USER + " \"DatabaseAdmin CollectionAdmin\" && role " + READ_USER + " \"DatabaseReadOnly CollectionReadOnly\"",
            "}",
            "attempt=0",
            "until reconcile >/dev/null 2>&1; do",
            "  attempt=$((attempt + 1))",
            "  if [ \"$attempt\" -eq 24 ]; then echo \"graal: comptes graal_ro et graal_rw toujours pas poses, nouvel essai chaque minute\" >&2; fi",
            "  if [ \"$attempt\" -lt 24 ]; then sleep 5 & wait $!; else sleep 60 & wait $!; fi",
            "done",
            "echo \"graal: comptes graal_ro et graal_rw poses\"",
            "while :; do sleep 3600 & wait $!; done",
            "");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Registres admis ({@value EngineImages#IMAGE_REGISTRIES}) ; vide : aucune contrainte (DP-1). */
    @Value("${" + EngineImages.IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = EngineImages.registries(imageRegistries);
    }

    public MilvusEngine(@Value("${graal.datastore.milvus.image:}") String image) {
        this.image = image == null ? "" : image.strip();
    }

    @Override
    public String id() {
        return DataStoreEngines.MILVUS;
    }

    @Override
    public String unavailable() {
        return EngineImages.unavailable("graal.datastore.milvus.image", this.image, this.imageRegistries);
    }

    @Override
    public String image() {
        return this.image;
    }

    @Override
    public String version() {
        return EngineImages.tag(this.image, null);
    }

    @Override
    public List<DataStorePort> ports() {
        return List.of(new DataStorePort("grpc", GRPC_PORT, false), new DataStorePort("rest", REST_PORT, false));
    }

    @Override
    public String statefulSetTemplate() {
        return "datastore.milvus.statefulset.yaml.ftl";
    }

    @Override
    public int runAsUser() {
        return 1000;
    }

    /** Le groupe 0 : l'image ne se lit QUE par lui ({@code /milvus/lib} et {@code /milvus/configs} en {@code drwxrwxr--}). */
    @Override
    public List<Integer> supplementalGroups() {
        return List.of(0);
    }

    @Override
    public Map<String, Object> model(DataStore dataStore) {
        Map<String, Object> model = new HashMap<>();
        model.put("grpcPort", GRPC_PORT);
        model.put("restPort", REST_PORT);
        model.put("metricsPort", METRICS_PORT);
        model.put("startScript", START_SCRIPT);
        model.put("accountsScript", ACCOUNTS_SCRIPT);
        return model;
    }

    @Override
    public DataStoreCredentials newCredentials() {
        return new DataStoreCredentials(EngineImages.password(), EngineImages.password(), EngineImages.password());
    }

    /** En clair : {@code common.security.defaultRootPassword} et le conteneur {@code accounts} les lisent (secretKeyRef). */
    @Override
    public Map<String, String> secretData(DataStoreCredentials credentials) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("root-password", credentials.admin());
        data.put("rw-password", credentials.write());
        data.put("ro-password", credentials.read());
        return data;
    }

    /** gRPC d'abord (la connexion gérée), puis REST v2 (que joint le low-code). */
    @Override
    public List<DataStoreEndpoint> endpoints(DataStore dataStore, String host) {
        return List.of(
                new DataStoreEndpoint("grpc", "grpc+tls", host, GRPC_PORT, "https://" + host + ":" + GRPC_PORT),
                new DataStoreEndpoint("rest", "https", host, REST_PORT, "https://" + host + ":" + REST_PORT));
    }

    @Override
    public String readUsername() {
        return READ_USER;
    }

    @Override
    public String writeUsername(DataStore dataStore) {
        return WRITE_USER;
    }
}
