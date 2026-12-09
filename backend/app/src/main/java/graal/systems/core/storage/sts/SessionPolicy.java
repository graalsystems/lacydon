package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * La politique de SESSION d'un run ([ADR 0101]) : les droits effectifs sont l'INTERSECTION de la politique du
 * rôle et de celle-ci (Ceph, {@code rgw_common.cc} {@code evaluate_iam_policies} ; MinIO de même).
 *
 * <h2>Deux bornes, et pourquoi elles sont vérifiées ICI, avant tout appel</h2>
 * <ul>
 *   <li><strong>{@value #MAX_BYTES} octets</strong> : {@code MAX_POLICY_SIZE} de {@code rgw_sts.h} (Ceph 20.2.4) ;
 *       au-delà, RGW répond 400 {@code PackedPolicyTooLarge} (mesuré : 2711 octets).</li>
 *   <li><strong>{@value #MAX_ARN_BYTES} octets UTF-8 par ARN ou valeur de condition</strong> (des OCTETS, pas des
 *       caractères : « € » en fait 3 — revue sécurité du 2026-11-01 ; les clés sont de plus ASCII seulement,
 *       {@link RunStorageScope}) : mesuré le 2026-11-01
 *       sur un RGW 20.2.4 LOCAL, une politique de session dont UNE ressource fait 1024 caractères ou plus fait
 *       TOMBER le processus radosgw (connexion coupée, plus aucune réponse) ; 768 passe. Cause probable, non
 *       prouvée par une trace : l'analyse d'ARN par {@code std::regex} ({@code rgw_arn.cc}) sur la pile d'une
 *       coroutine. Une clé d'objet S3 peut faire 1024 octets, et un préfixe de staging hadoop contient des
 *       valeurs du JOB : sans cette borne, un job écrirait de quoi arrêter le RGW partagé.</li>
 * </ul>
 * <p>Si la forme exacte (un objet par bibliothèque) dépasse {@value #MAX_BYTES}, les objets d'un même bucket sont
 * ramenés à leur plus long préfixe commun coupé au dernier {@code /} (lecture seule) — SEULEMENT si ce préfixe fait au
 * moins {@value #MIN_COLLAPSED_PREFIX_BYTES} octets. Les clés de bibliothèque réelles sont des UUID à la RACINE du
 * bucket ({@code S3LibraryBlobStorageAdapter}) : leur préfixe commun est vide, et le regroupement ouvrirait le bucket
 * entier (revue sécurité du 2026-11-01). Sinon, refus nommé {@code SCOPE_TOO_LARGE} — jamais un élargissement.</p>
 */
public final class SessionPolicy {

    public static final int MAX_BYTES = 2048;
    public static final int MAX_ARN_BYTES = 512;
    /** Un préfixe regroupé plus court ouvrirait trop large (un préfixe vide = le bucket entier). */
    public static final int MIN_COLLAPSED_PREFIX_BYTES = 16;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> READ = List.of("s3:GetObject");
    private static final List<String> WRITE = List.of("s3:GetObject", "s3:PutObject", "s3:DeleteObject",
            "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts");

    private SessionPolicy() {
    }

    /** La politique de {@code scope}, ou {@code SCOPE_TOO_LARGE}. */
    public static String of(RunStorageScope scope) {
        if (scope == null || scope.isEmpty()) {
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.SCOPE_TOO_LARGE, "empty scope");
        }
        String exact = render(scope.grants());
        if (bytes(exact) <= MAX_BYTES) {
            return exact;
        }
        String collapsed = render(collapse(scope.grants()));
        if (bytes(collapsed) <= MAX_BYTES) {
            return collapsed;
        }
        throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.SCOPE_TOO_LARGE,
                "the run names too many objects for a " + MAX_BYTES + "-byte session policy");
    }

    /** Les objets lus d'un même bucket ramenés à leur préfixe commun (coupé au dernier {@code /}). */
    static List<RunStorageScope.Grant> collapse(List<RunStorageScope.Grant> grants) {
        Map<String, List<String>> readObjects = new TreeMap<>();
        List<RunStorageScope.Grant> out = new ArrayList<>();
        for (RunStorageScope.Grant g : grants) {
            if (!g.prefix() && !g.write()) {
                readObjects.computeIfAbsent(g.bucket(), b -> new ArrayList<>()).add(g.key());
            } else {
                out.add(g);
            }
        }
        readObjects.forEach((bucket, keys) -> {
            String common = keys.getFirst();
            for (String k : keys) {
                int i = 0;
                while (i < common.length() && i < k.length() && common.charAt(i) == k.charAt(i)) {
                    i++;
                }
                common = common.substring(0, i);
            }
            int slash = common.lastIndexOf('/');
            common = slash < 0 ? "" : common.substring(0, slash + 1);
            if (keys.size() == 1) {
                out.add(RunStorageScope.Grant.readObject(bucket, keys.getFirst()));
                return;
            }
            if (bytes(common) < MIN_COLLAPSED_PREFIX_BYTES) {
                throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.SCOPE_TOO_LARGE,
                        "the run names too many objects of one bucket, without a common prefix of at least "
                                + MIN_COLLAPSED_PREFIX_BYTES + " bytes, for a " + MAX_BYTES + "-byte session policy");
            }
            out.add(RunStorageScope.Grant.readPrefix(bucket, common));
        });
        return out;
    }

    private static String render(List<RunStorageScope.Grant> grants) {
        Map<String, List<String>> objectsByActions = new LinkedHashMap<>();
        List<Object> statements = new ArrayList<>();
        Map<String, List<String>> listPrefixes = new TreeMap<>();
        for (RunStorageScope.Grant g : grants) {
            List<String> actions = g.write() ? WRITE : READ;
            String resource = bounded(arn(g.bucket(), g.key() + (g.prefix() ? "*" : "")));
            objectsByActions.computeIfAbsent(String.join(",", actions), a -> new ArrayList<>()).add(resource);
            if (g.prefix()) {
                listPrefixes.computeIfAbsent(g.bucket(), b -> new ArrayList<>()).add(bounded(g.key() + "*"));
            }
        }
        objectsByActions.forEach((actions, resources) -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("Effect", "Allow");
            s.put("Action", List.of(actions.split(",")));
            s.put("Resource", resources);
            statements.add(s);
        });
        listPrefixes.forEach((bucket, prefixes) -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("Effect", "Allow");
            s.put("Action", "s3:ListBucket");
            s.put("Resource", arn(bucket, null));
            s.put("Condition", Map.of("StringLike", Map.of("s3:prefix", prefixes)));
            statements.add(s);
        });
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("Version", "2012-10-17");
        policy.put("Statement", statements);
        return JSON.writeValueAsString(policy);
    }

    static String arn(String bucket, String key) {
        return "arn:aws:s3:::" + bucket + (key == null ? "" : "/" + key);
    }

    /** Toute chaîne d'ARN ou de condition passe ici : au-delà de {@value #MAX_ARN_BYTES} octets UTF-8, refus. */
    private static String bounded(String value) {
        if (bytes(value) > MAX_ARN_BYTES) {
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.SCOPE_TOO_LARGE,
                    "a granted key is longer than " + MAX_ARN_BYTES + " bytes once in an ARN");
        }
        return value;
    }

    static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }
}
