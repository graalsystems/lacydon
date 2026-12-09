package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.system.Device;
import graal.systems.system.Event;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.amqp.core.AmqpAdmin;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Dette 61 : l'ordre et la robustesse de la révocation, sans broker ni base. */
class EdgeDeviceRevocationTest {

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        return tenant;
    }

    private static Device device() {
        Device device = new Device();
        device.setId("d1");
        return device;
    }

    @Test
    @DisplayName("coupe la connexion même si la base échoue ; rejoue la coupure après le cache d'authentification")
    void closesFirstAndAgain() throws Exception {
        EdgeStore store = Mockito.mock(EdgeStore.class);
        Mockito.when(store.revokeDevice(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.error(new IllegalStateException("base indisponible")));
        AtomicInteger closes = new AtomicInteger();
        EdgeBrokerSessions sessions = id -> Mono.fromRunnable(closes::incrementAndGet);
        EdgeDeviceRevocation revocation = new EdgeDeviceRevocation(store, Mockito.mock(EdgeRunEvents.class), new DefaultInstantFactory(),
                () -> sessions, Duration.ofMillis(300));

        revocation.revoke(tenant(), device()).block(Duration.ofSeconds(5));

        assertThat(closes).as("coupée tout de suite, malgré l'erreur de base").hasValue(1);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (closes.get() < 2 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(closes).as("puis rejouée").hasValue(2);
    }

    @Test
    @DisplayName("broker en panne passagère : reprise ; runs ouverts en échec DEVICE_REVOKED")
    void retriesAndFailsOpenRuns() {
        EdgeStore store = Mockito.mock(EdgeStore.class);
        EdgeStore.RunRef open = new EdgeStore.RunRef("r1", "j1", "p1", "d1", "running");
        Mockito.when(store.revokeDevice(ArgumentMatchers.eq("t1"), ArgumentMatchers.eq("d1"), ArgumentMatchers.any()))
                .thenReturn(Mono.just(new EdgeStore.Revoked(1, 0, List.of(open))));
        EdgeRunEvents runs = Mockito.mock(EdgeRunEvents.class);
        Mockito.when(runs.fail(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(new Event()));
        AtomicInteger attempts = new AtomicInteger();
        EdgeBrokerSessions flaky = id -> Mono.defer(() -> attempts.incrementAndGet() < 2
                ? Mono.error(new IllegalStateException("broker injoignable")) : Mono.empty());
        new EdgeDeviceRevocation(store, runs, new DefaultInstantFactory(), () -> flaky, Duration.ofHours(1))
                .revoke(tenant(), device()).block(Duration.ofSeconds(10));

        assertThat(attempts).as("une reprise après l'échec").hasValue(2);
        Mockito.verify(runs).fail(ArgumentMatchers.eq("t1"), ArgumentMatchers.eq("d1"), ArgumentMatchers.eq(open),
                ArgumentMatchers.eq(EdgeRunEvents.DEVICE_REVOKED), ArgumentMatchers.isNull(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("sans broker dans le processus (edge coupé) : la boîte d'envoi est vidée quand même")
    void withoutBroker() {
        EdgeStore store = Mockito.mock(EdgeStore.class);
        Mockito.when(store.revokeDevice(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.just(new EdgeStore.Revoked(0, 0, List.of())));
        new EdgeDeviceRevocation(store, Mockito.mock(EdgeRunEvents.class), new DefaultInstantFactory(), () -> null, Duration.ofMillis(1))
                .revoke(tenant(), device()).block(Duration.ofSeconds(5));
        Mockito.verify(store).revokeDevice(ArgumentMatchers.eq("t1"), ArgumentMatchers.eq("d1"), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("RabbitEdgeBrokerSessions : supprime les trois files de session MQTT du client graal-<d>")
    void deletesTheSessionQueues() {
        AmqpAdmin admin = Mockito.mock(AmqpAdmin.class);
        List<String> deleted = new CopyOnWriteArrayList<>();
        Mockito.when(admin.deleteQueue(ArgumentMatchers.anyString())).thenAnswer(i -> deleted.add(i.getArgument(0)));
        new RabbitEdgeBrokerSessions(admin).close("d1").block(Duration.ofSeconds(5));
        assertThat(deleted).containsExactly("mqtt-subscription-graal-d1qos1", "mqtt-subscription-graal-d1qos0", "mqtt-will-graal-d1");
    }
}
