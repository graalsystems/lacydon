// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.yarn;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Bridge;
import graal.systems.system.port.BucketKeysPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * ADR 0054: an external Hadoop client receives the S3 keys of the bridge's bucket in {@code graal-s3.env}, with the
 * token file only, and if the bridge's identity is entitled to them ({@link BucketKeysPort}) — never in an XML, which
 * {@code job.xml} copies into staging. Dummy values.
 */
class YarnClientS3KeysTest {

    private static final byte[] KEY = "yarn-bridge-test-key-of-at-least-32-bytes".getBytes(StandardCharsets.UTF_8);
    private final BucketKeysPort port = Mockito.mock(BucketKeysPort.class);
    private final YarnApplications apps = new YarnApplications(new YarnBridgeTokens(KEY),
            new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "img", 600), null, null, null, null, null)
            .withBucketKeys(this.port);
    private final Tenant tenant = tenant();

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }

    private static Bridge bridge() {
        Bridge bridge = new Bridge();
        bridge.setId("bridge-1");
        bridge.setType("yarn");
        Metadata m = new Metadata();
        m.set(YarnApplications.META_BUCKET, "energie-demo");
        m.set(YarnApplications.META_IDENTITY, "identity-1");
        m.set(YarnApplications.META_PROJECT, "project-1");
        m.set("s3_endpoint", "http://s3.internal:8333");
        bridge.setMetadata(m);
        return bridge;
    }

    @Test
    @DisplayName("with the token: graal-s3.env carries the bucket keys, requested for the identity, project and bucket of the bridge")
    void keysComeWithTheToken() {
        Mockito.when(this.port.keysFor(any(), any(), any(), any()))
                .thenReturn(Mono.just(Optional.of(new BucketKeysPort.Keys("FAKEACCESS", "fake/secret+key="))));
        Map<String, String> files = this.apps.clientConfiguration(this.tenant, bridge(), true, true).block();
        assertThat(files).containsKeys(YarnClientConfig.TOKEN_FILE, YarnClientConfig.S3_FILE);
        assertThat(files.get(YarnClientConfig.S3_FILE))
                .contains("\nAWS_ACCESS_KEY_ID=FAKEACCESS\n").endsWith("\nAWS_SECRET_ACCESS_KEY=fake/secret+key=\n");
        Mockito.verify(this.port).keysFor(this.tenant, "identity-1", "project-1", "energie-demo");
        for (String xml : new String[]{"core-site.xml", "yarn-site.xml", "mapred-site.xml"}) {
            assertThat(files.get(xml)).doesNotContain("FAKEACCESS").doesNotContain("fake/secret");
        }
    }

    @Test
    @DisplayName("a bucket declared with the platform's S3 administration key: the token, no key handed over")
    void platformAdminKeysNeverLeave() {
        Mockito.when(this.port.keysFor(any(), any(), any(), any()))
                .thenReturn(Mono.just(Optional.of(new BucketKeysPort.Keys(" ADMINACCESS ", "admin/secret="))));
        YarnApplications guarded = this.apps.withPlatformAdminAccessKey("ADMINACCESS");
        Map<String, String> files = guarded.clientConfiguration(this.tenant, bridge(), true, true).block();
        assertThat(files).containsKey(YarnClientConfig.TOKEN_FILE).doesNotContainKey(YarnClientConfig.S3_FILE);
        assertThat(String.join("", files.values())).doesNotContain("ADMINACCESS").doesNotContain("admin/secret");
    }

    @Test
    @DisplayName("the guard does not touch an ordinary bucket key")
    void ordinaryKeysStillLeave() {
        Mockito.when(this.port.keysFor(any(), any(), any(), any()))
                .thenReturn(Mono.just(Optional.of(new BucketKeysPort.Keys("FAKEACCESS", "fake/secret+key="))));
        Map<String, String> files = this.apps.withPlatformAdminAccessKey("ADMINACCESS")
                .clientConfiguration(this.tenant, bridge(), true, true).block();
        assertThat(files).containsKey(YarnClientConfig.S3_FILE);
    }

    @Test
    @DisplayName("without the token (plain reader): neither token nor key, and the keys are not even read")
    void noTokenNoKeys() {
        Map<String, String> files = this.apps.clientConfiguration(this.tenant, bridge(), false, false).block();
        assertThat(files).containsKey("core-site.xml").doesNotContainKeys(YarnClientConfig.TOKEN_FILE, YarnClientConfig.S3_FILE);
        Mockito.verifyNoInteractions(this.port);
    }

    @Test
    @DisplayName("the token without the keys (caller that is not a user): the keys are not even read")
    void tokenWithoutKeys() {
        assertThat(this.apps.clientConfiguration(this.tenant, bridge(), true, false).block())
                .containsKey(YarnClientConfig.TOKEN_FILE).doesNotContainKey(YarnClientConfig.S3_FILE);
        Mockito.verifyNoInteractions(this.port);
    }

    @Test
    @DisplayName("identity without permission on the bucket: the token, no key; bridge without token key: neither")
    void refusedOrDisabled() {
        Mockito.when(this.port.keysFor(any(), any(), any(), any())).thenReturn(Mono.just(Optional.empty()));
        assertThat(this.apps.clientConfiguration(this.tenant, bridge(), true, true).block())
                .containsKey(YarnClientConfig.TOKEN_FILE).doesNotContainKey(YarnClientConfig.S3_FILE);

        YarnApplications disabled = new YarnApplications(null,
                new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "img", 600), null, null, null, null, null)
                .withBucketKeys(this.port);
        Mockito.reset(this.port);
        assertThat(disabled.clientConfiguration(this.tenant, bridge(), true, true).block())
                .doesNotContainKeys(YarnClientConfig.TOKEN_FILE, YarnClientConfig.S3_FILE);
        Mockito.verifyNoInteractions(this.port);
    }

    @Test
    @DisplayName("a key that a shell or --env-file would interpret (blank, $, quote, newline): no file")
    void unsafeKeysAreNotWritten() {
        for (String bad : new String[]{"a b", "a$b", "a\"b", "a\nB=c", "a`b", ""}) {
            assertThat(YarnClientConfig.s3Env(new BucketKeysPort.Keys("FAKEACCESS", bad))).as(bad).isEmpty();
            assertThat(YarnClientConfig.s3Env(new BucketKeysPort.Keys(bad, "fakesecret"))).as(bad).isEmpty();
        }
        assertThat(new BucketKeysPort.Keys("FAKEACCESS", "fakesecret").toString()).doesNotContain("FAKE").doesNotContain("fake");
    }

    // --- H11 (ADR 0105): TEMPORARY keys (STS GetSessionToken) ----------------------------------------------------

    private static BucketKeysPort.Keys bucketKeys(String endpoint) {
        return new BucketKeysPort.Keys("FAKEACCESS", "fake/secret+key=", null, endpoint, null);
    }

    @Test
    @DisplayName("H11: STS armed, bucket on the same host: graal-s3.env carries temporary keys AND their token, never the bucket keys")
    void temporaryKeysReplaceTheBucketKeys() {
        java.util.List<String> calls = new java.util.ArrayList<>();
        YarnS3SessionTokens sts = new YarnS3SessionTokens("https://S3.internal:8333", 3600, (endpoint, keys, seconds) -> {
            calls.add(endpoint + " " + keys.accessKey() + " " + seconds);
            return new BucketKeysPort.Keys("TMPACCESS", "tmp/secret", "FwoGZXIvYXdzEJr//////////wEaD+token=", keys.endpoint(), null);
        });
        Mockito.when(this.port.keysFor(any(), any(), any(), any())).thenReturn(Mono.just(Optional.of(bucketKeys("https://s3.internal:8333"))));
        String env = this.apps.withSessionTokens(sts).clientConfiguration(this.tenant, bridge(), true, true).block().get(YarnClientConfig.S3_FILE);
        assertThat(env).contains("TEMPORARY").contains("\nAWS_ACCESS_KEY_ID=TMPACCESS\n").contains("\nAWS_SECRET_ACCESS_KEY=tmp/secret\n")
                .endsWith("\nAWS_SESSION_TOKEN=FwoGZXIvYXdzEJr//////////wEaD+token=\n")
                .doesNotContain("FAKEACCESS").doesNotContain("fake/secret");
        assertThat(calls).containsExactly("https://S3.internal:8333 FAKEACCESS 3600");
    }

    @Test
    @DisplayName("H11: fails closed — bucket on another host (STS never called), STS in error: no graal-s3.env")
    void failsClosed() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        YarnS3SessionTokens sts = new YarnS3SessionTokens("https://s3.internal:8333", 3600, (endpoint, keys, seconds) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("STS unavailable");
        });
        this.apps.withSessionTokens(sts);
        Mockito.when(this.port.keysFor(any(), any(), any(), any())).thenReturn(Mono.just(Optional.of(bucketKeys("https://s3.elsewhere.example"))));
        assertThat(this.apps.clientConfiguration(this.tenant, bridge(), true, true).block())
                .containsKey(YarnClientConfig.TOKEN_FILE).doesNotContainKey(YarnClientConfig.S3_FILE);
        assertThat(calls).hasValue(0);
        Mockito.when(this.port.keysFor(any(), any(), any(), any())).thenReturn(Mono.just(Optional.of(bucketKeys("s3.internal:8333"))));
        assertThat(this.apps.clientConfiguration(this.tenant, bridge(), true, true).block()).doesNotContainKey(YarnClientConfig.S3_FILE);
        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("H11: STS not armed = bucket keys (unchanged); out-of-range settings refused at startup; hostile token not written")
    void settingsAndUnsafeToken() {
        assertThat(new YarnS3SessionTokens("", 43200).enabled()).isFalse();
        assertThat(new YarnS3SessionTokens("", 43200).exchange(Optional.of(bucketKeys(null))).block()).contains(bucketKeys(null));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new YarnS3SessionTokens("https://s3:8333", 60))
                .hasMessageContaining("GRAAL_YARN_S3_SESSION_SECONDS");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new YarnS3SessionTokens("s3.internal", 3600))
                .hasMessageContaining("GRAAL_YARN_S3_STS_ENDPOINT");
        assertThat(YarnClientConfig.s3Env(new BucketKeysPort.Keys("A", "B", "x\nAWS_ACCESS_KEY_ID=other", null, null))).isEmpty();
        assertThat(new BucketKeysPort.Keys("A", "B", "token", "e", "r").toString()).doesNotContain("token");
    }
}
