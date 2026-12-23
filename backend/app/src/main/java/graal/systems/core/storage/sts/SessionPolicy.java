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
 * The SESSION policy of a run ([ADR 0101]): the effective permissions are the INTERSECTION of the role's
 * policy and this one (Ceph, {@code rgw_common.cc} {@code evaluate_iam_policies}; MinIO likewise).
 *
 * <h2>Two bounds, and why they are checked HERE, before any call</h2>
 * <ul>
 *   <li><strong>{@value #MAX_BYTES} bytes</strong>: {@code MAX_POLICY_SIZE} of {@code rgw_sts.h} (Ceph 20.2.4);
 *       beyond it, RGW answers 400 {@code PackedPolicyTooLarge} (measured: 2711 bytes).</li>
 *   <li><strong>{@value #MAX_ARN_BYTES} UTF-8 bytes per ARN or condition value</strong> (BYTES, not
 *       characters: "€" takes 3 — security review of 2026-11-01; keys are moreover ASCII only,
 *       {@link RunStorageScope}): measured on 2026-11-01
 *       on a LOCAL RGW 20.2.4, a session policy of which ONE resource is 1024 characters or more
 *       BRINGS DOWN the radosgw process (connection cut, no more responses at all); 768 passes. Probable cause,
 *       not
 *       proven by a trace: ARN parsing by {@code std::regex} ({@code rgw_arn.cc}) on the stack of a
 *       coroutine. An S3 object key can be 1024 bytes long, and a hadoop staging prefix contains
 *       values from the JOB: without this bound, a job could write what it takes to stop the shared RGW.</li>
 * </ul>
 * <p>If the exact form (one object per library) exceeds {@value #MAX_BYTES}, the objects of the same bucket are
 * reduced to their longest common prefix cut at the last {@code /} (read-only) — ONLY if that prefix is at
 * least {@value #MIN_COLLAPSED_PREFIX_BYTES} bytes. Real library keys are UUIDs at the ROOT of the
 * bucket ({@code S3LibraryBlobStorageAdapter}): their common prefix is empty, and grouping them would open the
 * whole
 * bucket (security review of 2026-11-01). Otherwise, explicit refusal {@code SCOPE_TOO_LARGE} — never a
 * widening.</p>
 */
public final class SessionPolicy {

    public static final int MAX_BYTES = 2048;
    public static final int MAX_ARN_BYTES = 512;
    /** A shorter grouped prefix would open too widely (an empty prefix = the whole bucket). */
    public static final int MIN_COLLAPSED_PREFIX_BYTES = 16;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> READ = List.of("s3:GetObject");
    private static final List<String> WRITE = List.of("s3:GetObject", "s3:PutObject", "s3:DeleteObject",
            "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts");

    private SessionPolicy() {
    }

    /** The policy of {@code scope}, or {@code SCOPE_TOO_LARGE}. */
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

    /** The objects read from the same bucket reduced to their common prefix (cut at the last {@code /}). */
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

    /** Every ARN or condition string goes through here: beyond {@value #MAX_ARN_BYTES} UTF-8 bytes, refusal. */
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
