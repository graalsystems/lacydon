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
 * Milvus 2.5 STANDALONE (Apache 2.0), managed vector store (ADR 0120, lot 8): ONE replica (policy and capacity
 * require max = 1), EMBEDDED etcd (listening on the pod loopback) and LOCAL storage on the volume;
 * distributed mode (etcd ×3, object storage, message queue) is out of v1.
 *
 * <p>Authentication ({@code common.security.authorizationEnabled}): {@code root} = administration (password
 * drawn by graal-api, {@code common.security.defaultRootPassword}, applied at the FIRST start; HELD secret,
 * handed to no one), {@code graal_rw} (privileges {@code DatabaseAdmin} + {@code CollectionAdmin}: create,
 * write, delete collections; held secret) and {@code graal_ro} ({@code DatabaseReadOnly} + {@code
 * CollectionReadOnly}; held secret, {@code /datastore/read}), set and realigned by the {@code accounts}
 * container (REST v2, the image's curl). One-way TLS ({@code tlsMode 1}) on the store's certificate, gRPC 19530
 * and REST v2 on a DISTINCT port, 19560 (on the shared port, Milvus 2.5 refuses any TLS: "tls mode must be
 * 0").</p>
 *
 * <p><b>Non-root, but with group 0</b>: the official image runs as root, and its folders {@code /milvus/lib} and
 * {@code /milvus/configs} are {@code drwxrwxr--} (root:root) — an arbitrary uid cannot traverse them
 * ("exec: milvus: Permission denied", measured). The pod runs as uid/gid 1000 with SUPPLEMENTAL group 0
 * ({@code supplementalGroups: [0]}): compatible with PSA restricted (runAsNonRoot, capabilities dropped, seccomp
 * RuntimeDefault, read-only root). Kyverno, from reading the policies of the operator's
 * platform (2026-11-16): no rule applies to
 * {@code supplementalGroups} ({@code tenant-guardrails}: Harbor images, privileged, host namespaces); not yet
 * created on dev. A derived image without this group is the alternative (ADR 0120 §3).</p>
 *
 * <p><b>Inspection: 501</b> {@code datastore.milvus.inspect} — measured: with embedded etcd and authentication,
 * listing the collections from an account other than root fails ("etcdserver: invalid auth token", the caller's
 * gRPC token goes to the embedded etcd); describing and querying a NAMED collection work.</p>
 *
 * <p>Measured on 2026-11-14 under Docker, {@code milvusdb/milvus:v2.5.18}, uid 1000 + group 0, read-only root,
 * all capabilities dropped, default seccomp: startup, REST TLS on 19560 (plaintext refused), {@code root:Milvus}
 * refused, the drawn password accepted, {@code accounts} container idempotent, {@code graal_ro} refused on
 * creation and on insert, {@code graal_rw} creates and inserts.</p>
 */
@Component
public class MilvusEngine implements DataStoreEngine {

    public static final int GRPC_PORT = 19530;
    public static final int REST_PORT = 19560;
    public static final int METRICS_PORT = 9091;
    static final String ADMIN_USER = "root";
    static final String WRITE_USER = "graal_rw";
    static final String READ_USER = "graal_ro";

    /** Startup: the embedded etcd configuration (pod loopback only) under /tmp, then standalone Milvus. */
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
     * The {@code accounts} container: on the pod loopback (REST v2 over TLS, pinned certificate, Service name
     * resolved to 127.0.0.1), creates {@code graal_rw} and {@code graal_ro} if missing, their roles and privileges,
     * then waits. Idempotent, never exits with an error; alphanumeric passwords read from the variables.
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
            "  if [ \"$attempt\" -eq 24 ]; then echo \"graal: accounts graal_ro and graal_rw still not set up, retrying every minute\" >&2; fi",
            "  if [ \"$attempt\" -lt 24 ]; then sleep 5 & wait $!; else sleep 60 & wait $!; fi",
            "done",
            "echo \"graal: accounts graal_ro and graal_rw set up\"",
            "while :; do sleep 3600 & wait $!; done",
            "");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Allowed registries ({@value EngineImages#IMAGE_REGISTRIES}); empty: no constraint (DP-1). */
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

    /** Group 0: the image can ONLY be read through it ({@code /milvus/lib}, {@code /milvus/configs}: {@code drwxrwxr--}). */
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

    /** In plaintext: {@code common.security.defaultRootPassword} and the {@code accounts} container read them (env). */
    @Override
    public Map<String, String> secretData(DataStoreCredentials credentials) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("root-password", credentials.admin());
        data.put("rw-password", credentials.write());
        data.put("ro-password", credentials.read());
        return data;
    }

    /** gRPC first (the managed connection), then REST v2 (which low-code connects to). */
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
