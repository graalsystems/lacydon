package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.scheduler.k8s.EngineStoragePolicies.Change;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Which addresses of the object storage a dedicated engine is opened to, over time (ADR 0113, point 5). */
class EngineStoragePoliciesTest {

    private static final String ENGINE = "dw-0123";
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final Instant LONG_AGO = NOW.minus(Duration.ofDays(90));

    private static List<Map<String, Object>> at(String... addresses) {
        return Arrays.stream(addresses).map(address -> Map.<String, Object>of("cidr", address + "/32", "ports", List.of(9000))).toList();
    }

    private static NetworkPolicy policy(String name, Instant created, String... addresses) {
        var spec = new NetworkPolicyBuilder().withNewMetadata().withName(name).withCreationTimestamp(created.toString()).endMetadata().withNewSpec();
        for (String address : addresses) {
            spec = spec.addNewEgress().addNewTo().withNewIpBlock().withCidr(address + "/32").endIpBlock().endTo()
                    .addNewPort().withProtocol("TCP").withPort(new IntOrString(9000)).endPort().endEgress();
        }
        return spec.endSpec().build();
    }

    private static NetworkPolicy storage(String suffix, Instant created, String... addresses) {
        return policy(ENGINE + "-storage-" + suffix, created, addresses);
    }

    private static Change change(Instant now, List<Map<String, Object>> addresses, NetworkPolicy... present) {
        return EngineStoragePolicies.change(ENGINE, addresses, List.of(present), now);
    }

    @Test
    @DisplayName("the storage has not moved: nothing to do, whatever the age of the policy and the order of the answers")
    void nothingWhenItHasNotMoved() {
        assertThat(change(NOW, at("192.0.2.1", "192.0.2.2"), storage("1", LONG_AGO, "192.0.2.2", "192.0.2.1"))).isEqualTo(new Change(false, List.of()));
    }

    @Test
    @DisplayName("the storage answers elsewhere: opened at once, the former address closed one hour later and not before")
    void theFormerAddressIsClosedAnHourLater() {
        NetworkPolicy former = storage("1", LONG_AGO, "192.0.2.1");
        assertThat(change(NOW, at("192.0.2.9"), former)).isEqualTo(new Change(true, List.of()));

        NetworkPolicy next = storage("2", NOW, "192.0.2.9");
        assertThat(change(NOW.plus(Duration.ofMinutes(59)), at("192.0.2.9"), next, former)).isEqualTo(new Change(false, List.of()));
        assertThat(change(NOW.plus(Duration.ofMinutes(60)), at("192.0.2.9"), next, former))
                .isEqualTo(new Change(false, List.of(former.getMetadata().getName())));
    }

    @Test
    @DisplayName("an address the name no longer gives is closed in the end, even when the others stay")
    void anAddressThatLeftIsClosedInTheEnd() {
        NetworkPolicy three = storage("1", LONG_AGO, "192.0.2.1", "192.0.2.2", "192.0.2.3");
        assertThat(change(NOW, at("192.0.2.1", "192.0.2.2"), three).open()).isTrue();
    }

    @Test
    @DisplayName("a name that gives its addresses in turn: what was opened in the last hour is not opened again, and stays open")
    void addressesGivenInTurn() {
        NetworkPolicy first = storage("1", NOW.minus(Duration.ofMinutes(50)), "192.0.2.1", "192.0.2.2");
        NetworkPolicy second = storage("2", NOW.minus(Duration.ofMinutes(20)), "192.0.2.3", "192.0.2.4");
        assertThat(change(NOW, at("192.0.2.2", "192.0.2.3"), first, second)).isEqualTo(new Change(false, List.of()));
        assertThat(change(NOW, at("192.0.2.2", "192.0.2.5"), first, second)).isEqualTo(new Change(true, List.of()));
    }

    @Test
    @DisplayName("back to a former address: opened again, before the policy that still names it is deleted")
    void backToAFormerAddress() {
        NetworkPolicy former = storage("1", LONG_AGO, "192.0.2.1");
        NetworkPolicy last = storage("2", NOW.minus(Duration.ofMinutes(30)), "192.0.2.9");
        assertThat(change(NOW, at("192.0.2.1"), former, last)).isEqualTo(new Change(true, List.of()));
    }

    @Test
    @DisplayName("the policy that isolates the engine counts for nothing here and is never deleted, nor any other policy of the engine")
    void theIsolationIsNeverTouched() {
        NetworkPolicy isolation = policy(ENGINE, LONG_AGO, "192.0.2.1");
        NetworkPolicy other = policy(ENGINE + "-of-the-operator", LONG_AGO, "192.0.2.1");
        assertThat(change(NOW, at("192.0.2.1"), isolation, other)).isEqualTo(new Change(true, List.of()));
        assertThat(change(NOW, at("192.0.2.1"), isolation, other, storage("1", LONG_AGO.plusSeconds(1), "192.0.2.1")))
                .isEqualTo(new Change(false, List.of()));
    }
}
