// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.yarn;

import graal.systems.system.port.BucketKeysPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mode AssumeRole des clés d'un client Hadoop externe (ADR 0105, H11 ; 2026-11-06) : l'appelant de la plateforme assume
 * le rôle du pont, la politique de session borne au SEUL bucket du pont ; refus et pannes ne rendent aucune clé (jamais
 * les clés durables). Valeurs factices.
 */
class YarnS3AssumeRoleTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BucketKeysPort.Keys BUCKET_KEYS =
            new BucketKeysPort.Keys("DURABLE", "durable/secret", null, "http://10.0.40.1", "us-east-1");

    @Test
    @DisplayName("la politique de session : lecture-écriture sur le seul bucket, JSON valide, sous 2048 octets")
    void policyIsBoundToTheBucket() {
        String policy = YarnS3SessionTokens.bucketPolicy("energie-demo");
        JsonNode p = JSON.readTree(policy);
        List<String> resources = new ArrayList<>();
        p.get("Statement").forEach(s -> s.get("Resource").forEach(r -> resources.add(r.asString())));
        assertThat(resources).containsExactlyInAnyOrder("arn:aws:s3:::energie-demo/*", "arn:aws:s3:::energie-demo");
        assertThat(policy).doesNotContain("s3:*").doesNotContain("arn:aws:s3:::*");
        assertThat(policy.getBytes(StandardCharsets.UTF_8).length).isLessThan(2048);
    }

    @Test
    @DisplayName("AssumeRole : clés temporaires avec jeton, politique du bucket du pont, endpoint du bucket gardé")
    void assumeRoleGivesTemporaryKeys() {
        AtomicReference<String> seenPolicy = new AtomicReference<>();
        AtomicReference<String> seenName = new AtomicReference<>();
        YarnS3SessionTokens sts = new YarnS3SessionTokens("http://10.0.40.1", 43200).withRole((name, policy, seconds) -> {
            seenName.set(name);
            seenPolicy.set(policy);
            assertThat(seconds).isEqualTo(43200);
            return new BucketKeysPort.Keys("TEMP", "temp/secret", "TOKEN", null, null);
        });

        Optional<BucketKeysPort.Keys> keys = sts.exchange(Optional.of(BUCKET_KEYS), "energie-demo", "graal-yarn-d81e7f24").block();

        assertThat(keys).isPresent();
        assertThat(keys.get().accessKey()).isEqualTo("TEMP");
        assertThat(keys.get().sessionToken()).isEqualTo("TOKEN");
        assertThat(keys.get().endpoint()).isEqualTo("http://10.0.40.1");
        assertThat(seenPolicy.get()).isEqualTo(YarnS3SessionTokens.bucketPolicy("energie-demo"));
        assertThat(seenName.get()).isEqualTo("graal-yarn-d81e7f24");
    }

    @Test
    @DisplayName("un bucket servi par un autre hôte, un nom de bucket non accordable, un refus du STS : aucune clé")
    void closedOnEveryFailure() {
        YarnS3SessionTokens refused = new YarnS3SessionTokens("http://10.0.40.1", 3600).withRole((n, p, s) -> {
            throw new IllegalStateException("AccessDenied");
        });
        assertThat(refused.exchange(Optional.of(BUCKET_KEYS), "energie-demo", "x").block()).isEmpty();

        YarnS3SessionTokens neverCalled = new YarnS3SessionTokens("http://10.0.40.1", 3600).withRole((n, p, s) -> {
            throw new AssertionError("le STS ne doit pas être appelé");
        });
        BucketKeysPort.Keys elsewhere = new BucketKeysPort.Keys("D", "d", null, "https://s3.ailleurs.example", null);
        assertThat(neverCalled.exchange(Optional.of(elsewhere), "energie-demo", "x").block()).isEmpty();
        assertThat(neverCalled.exchange(Optional.of(BUCKET_KEYS), "Nom*Invalide", "x").block()).isEmpty();
        assertThat(neverCalled.exchange(Optional.empty(), "energie-demo", "x").block()).isEmpty();
    }

    @Test
    @DisplayName("sans rôle ni clés de l'appelant : le mode d'avant (GetSessionToken signé par les clés du bucket)")
    void withoutRoleTheOldModeStays() {
        YarnS3SessionTokens sts = new YarnS3SessionTokens("http://10.0.40.1", 3600,
                (endpoint, keys, seconds) -> new BucketKeysPort.Keys("GST", "gst/secret", "GSTTOKEN", keys.endpoint(), keys.region()))
                .withRole("", "us-east-1", "", "");
        assertThat(sts.exchange(Optional.of(BUCKET_KEYS), "energie-demo", "x").block()).get()
                .extracting(BucketKeysPort.Keys::accessKey).isEqualTo("GST");
    }
}
