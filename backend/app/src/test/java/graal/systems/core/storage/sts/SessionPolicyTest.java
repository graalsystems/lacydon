package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0101: the session policy only grants what the job names, and never goes outside safe bounds. */
class SessionPolicyTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String EP = "http://rgw:80";

    @Test
    @DisplayName("libraries: GetObject on each named object, nothing else (no list, no write, no other bucket)")
    void exactObjectsOnly() {
        String p = SessionPolicy.of(RunStorageScope.of(EP, List.of(
                RunStorageScope.Grant.readObject("t1-libraries", "p/a.jar"),
                RunStorageScope.Grant.readObject("t1-libraries", "p/b.whl"))));
        JsonNode st = JSON.readTree(p).path("Statement");
        assertThat(st.size()).isEqualTo(1);
        assertThat(st.get(0).path("Action").toString()).isEqualTo("[\"s3:GetObject\"]");
        assertThat(st.get(0).path("Resource").toString())
                .isEqualTo("[\"arn:aws:s3:::t1-libraries/p/a.jar\",\"arn:aws:s3:::t1-libraries/p/b.whl\"]");
        assertThat(p).doesNotContain("PutObject", "ListBucket", "*");
    }

    @Test
    @DisplayName("hadoop staging: read under the prefix and list bounded by s3:prefix")
    void prefixWithBoundedList() {
        String p = SessionPolicy.of(RunStorageScope.of(EP, List.of(
                RunStorageScope.Grant.readPrefix("t1-datalake", "tmp/hadoop-yarn/staging/u/.staging/job_1/"))));
        assertThat(p).contains("arn:aws:s3:::t1-datalake/tmp/hadoop-yarn/staging/u/.staging/job_1/*")
                .contains("\"s3:ListBucket\"").contains("\"Resource\":\"arn:aws:s3:::t1-datalake\"")
                .contains("\"s3:prefix\":[\"tmp/hadoop-yarn/staging/u/.staging/job_1/*\"]")
                .doesNotContain("PutObject");
    }

    @Test
    @DisplayName("a key that is too long is refused BEFORE any call (1024 bytes in an ARN crash radosgw 20.2.4)")
    void longArnsNeverLeave() {
        assertThatThrownBy(() -> RunStorageScope.Grant.readPrefix("t1-datalake",
                "tmp/hadoop-yarn/staging/" + "u".repeat(600) + "/.staging/x/")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("review of 2026-11-01: a MULTI-BYTE key (“€” × 340: 366 characters, 1046 bytes in the ARN) never passes")
    void multiByteKeysNeverLeave() {
        String eurosAmount = "€".repeat(340);
        assertThat(("arn:aws:s3:::t1-libraries/" + eurosAmount).length()).isLessThan(SessionPolicy.MAX_ARN_BYTES);
        assertThat(SessionPolicy.bytes("arn:aws:s3:::t1-libraries/" + eurosAmount)).isGreaterThanOrEqualTo(1024);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", eurosAmount))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ASCII");
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "é")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "a\0b")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the longest key admitted on the longest bucket stays under 512 bytes per resource and per condition")
    void theLongestGrantableKeyStaysUnderTheArnBound() {
        String bucket = "b" + "a".repeat(61) + "z";
        String prefix = "p/".repeat(RunStorageScope.MAX_KEY_BYTES / 2);
        String p = SessionPolicy.of(RunStorageScope.of(EP, List.of(RunStorageScope.Grant.readPrefix(bucket, prefix))));
        JsonNode st = JSON.readTree(p).path("Statement");
        st.forEach(s -> {
            s.path("Resource").forEach(r -> assertThat(SessionPolicy.bytes(r.asText())).isLessThanOrEqualTo(SessionPolicy.MAX_ARN_BYTES));
            if (s.path("Resource").isTextual()) {
                assertThat(SessionPolicy.bytes(s.path("Resource").asText())).isLessThanOrEqualTo(SessionPolicy.MAX_ARN_BYTES);
            }
            s.path("Condition").path("StringLike").path("s3:prefix")
                    .forEach(v -> assertThat(SessionPolicy.bytes(v.asText())).isLessThanOrEqualTo(SessionPolicy.MAX_ARN_BYTES));
        });
        assertThatThrownBy(() -> RunStorageScope.Grant.readPrefix(bucket, prefix + "x/")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("review of 2026-11-01: REAL library keys (UUID at the root) are never grouped into a “whole bucket”")
    void realLibraryKeysAreNeverCollapsedToTheWholeBucket() {
        List<RunStorageScope.Grant> few = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            few.add(RunStorageScope.Grant.readObject("t1-libraries", java.util.UUID.randomUUID().toString()));
        }
        String p = SessionPolicy.of(RunStorageScope.of(EP, few));
        assertThat(p).doesNotContain("*", "ListBucket");
        assertThat(JSON.readTree(p).path("Statement").get(0).path("Resource").size()).isEqualTo(10);

        List<RunStorageScope.Grant> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(RunStorageScope.Grant.readObject("t1-libraries", java.util.UUID.randomUUID().toString()));
        }
        assertThatThrownBy(() -> SessionPolicy.of(RunStorageScope.of(EP, many)))
                .isInstanceOf(RunStorageCredentialsException.class).hasMessageContaining("SCOPE_TOO_LARGE");
    }

    @Test
    @DisplayName("a short common prefix (< 16 bytes) is not used for grouping: refusal")
    void aShortCommonPrefixIsRefused() {
        List<RunStorageScope.Grant> grants = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            grants.add(RunStorageScope.Grant.readObject("t1-libraries", "proj-42/lib-" + i + "-0123456789abcdef.jar"));
        }
        assertThatThrownBy(() -> SessionPolicy.of(RunStorageScope.of(EP, grants)))
                .isInstanceOf(RunStorageCredentialsException.class).hasMessageContaining("SCOPE_TOO_LARGE");
    }

    @Test
    @DisplayName("too many objects under a long common prefix: collapsed to it in READ, never more than 2048 bytes")
    void manyObjectsAreCollapsedReadOnly() {
        List<RunStorageScope.Grant> grants = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            grants.add(RunStorageScope.Grant.readObject("t1-libraries", "projects/proj-0042/libs/lib-" + i + "-0123456789abcdef.jar"));
        }
        String p = SessionPolicy.of(RunStorageScope.of(EP, grants));
        assertThat(p.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(SessionPolicy.MAX_BYTES);
        assertThat(p).contains("arn:aws:s3:::t1-libraries/projects/proj-0042/libs/*").doesNotContain("PutObject", "DeleteObject");
    }

    @Test
    @DisplayName("too many distinct prefixes: explicit refusal, never a widening")
    void tooLargeIsRefused() {
        List<RunStorageScope.Grant> grants = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            grants.add(RunStorageScope.Grant.readPrefix("t1-datalake", "staging-" + i + "-0123456789abcdef0123456789/"));
        }
        assertThatThrownBy(() -> SessionPolicy.of(RunStorageScope.of(EP, grants)))
                .isInstanceOf(RunStorageCredentialsException.class).hasMessageContaining("SCOPE_TOO_LARGE");
    }

    @Test
    @DisplayName("a wildcard in a named key is refused (it would widen the policy)")
    void wildcardsAreNotGrantable() {
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "a*")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("T1", "a")).isInstanceOf(IllegalArgumentException.class);
        // never "the whole bucket", never a . or .. segment, never an empty segment, a prefix ends with /
        assertThatThrownBy(() -> RunStorageScope.Grant.readPrefix("t1-datalake", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readPrefix("t1-datalake", "tmp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "a/../b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "a//b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "/a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the cache key is normalized: same scope in another order = same key; endpoints compared ignoring case and trailing slash")
    void normalizedKey() {
        RunStorageScope a = RunStorageScope.of("HTTP://RGW:80/", List.of(RunStorageScope.Grant.readObject("t1-libraries", "b"),
                RunStorageScope.Grant.readObject("t1-libraries", "a")));
        RunStorageScope b = RunStorageScope.of("http://rgw:80", List.of(RunStorageScope.Grant.readObject("t1-libraries", "a"),
                RunStorageScope.Grant.readObject("t1-libraries", "b"), RunStorageScope.Grant.readObject("t1-libraries", "a")));
        assertThat(a.key()).isEqualTo(b.key());
        assertThatThrownBy(() -> a.plus(RunStorageScope.of("http://other:80", List.of(RunStorageScope.Grant.readObject("t1-datalake", "x")))))
                .hasMessageContaining("NOT_ON_PLATFORM_STORE");
    }
}
