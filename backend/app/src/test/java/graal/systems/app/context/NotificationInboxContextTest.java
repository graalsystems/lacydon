package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.notification.Notification;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.notification.port.TenantManagerInputPort;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.NotificationRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /notifications} on the whole application: each notification says which one it is, when
 * and in which organization it was written and, for a run, where its page is; the inbox holds more
 * than one read returns.
 */
class NotificationInboxContextTest extends FullContextTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String MEDIA = "application/vnd.graal.systems.v1.notification+json";

    @Autowired
    NotificationRepositoryAdapter runNotifications;

    @Autowired
    NotificationManagerInputPort notifications;

    @Autowired
    TenantManagerInputPort tenants;

    @Autowired
    ObjectMapper mapper;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private WebTestClient.ResponseSpec get(String query) {
        return this.client.get().uri("/api/v1/notifications" + query)
                .header("X-Tenant", FullContext.TENANT_A)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header(HttpHeaders.ACCEPT, MEDIA)
                .exchange();
    }

    private List<Map<String, Object>> read(String query) {
        return get(query).expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<Map<String, Object>>>() {
                })
                .returnResult().getResponseBody();
    }

    /** Sent through the port, from JSON, as a sender's document would be read. */
    private void send(Map<String, Object> document) {
        send(FullContext.TENANT_A, document);
    }

    private void send(String tenantId, Map<String, Object> document) {
        Map<String, Object> mine = new LinkedHashMap<>(document);
        mine.put("to", "c7-user-a");
        this.notifications.sendNotification(this.tenants.findTenantById(tenantId).block(WAIT),
                this.mapper.convertValue(mine, Notification.class)).block(WAIT);
    }

    private Map<String, Object> bySubject(String subject) {
        return read("").stream().filter(n -> subject.equals(n.get("subject"))).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("the end of a run carries its time and the path of the run")
    void aRunNotificationSaysWhenAndWhere() {
        Job job = new Job();
        job.setId("job-" + UUID.randomUUID());
        job.setProjectId("prj-notify");
        job.setName("notify-" + UUID.randomUUID());
        JobRun run = new JobRun();
        run.setId("run-" + UUID.randomUUID());
        Instant before = Instant.now().minusSeconds(2);

        this.runNotifications.failedJobRun(this.tenants.findTenantById(FullContext.TENANT_A).block(WAIT),
                "c7-user-a", job, run).block(WAIT);

        Map<String, Object> read = read("").stream()
                .filter(n -> String.valueOf(n.get("body")).contains(run.getId())).findFirst().orElseThrow();
        assertThat(read.get("link")).isEqualTo("/projects/prj-notify/jobs/" + job.getId() + "/runs/" + run.getId());
        assertThat(Instant.parse((String) read.get("created"))).isBetween(before, Instant.now().plusSeconds(2));
    }

    @Test
    @DisplayName("the time is the server's, and a link that leaves the console is dropped")
    void whatASenderCannotChoose() {
        String subject = "hostile-" + UUID.randomUUID();
        send(Map.of("subject", subject, "created", "2000-01-01T00:00:00Z", "link", "//evil.example/x"));

        Map<String, Object> read = bySubject(subject);

        assertThat(read.get("link")).isNull();
        assertThat(Instant.parse((String) read.get("created"))).isAfter(Instant.now().minusSeconds(60));
    }

    @Test
    @DisplayName("each notification has an id that grows and names the organization it was written in")
    void whichOneAndWhere() {
        String first = "first-" + UUID.randomUUID();
        String second = "second-" + UUID.randomUUID();
        send(FullContext.TENANT_A, Map.of("subject", first, "id", 999_999_999L, "tenant_id", "elsewhere"));
        // The inbox is read by recipient: what another organization wrote is in it too.
        send(FullContext.TENANT_B, Map.of("subject", second, "id", 1, "tenant_id", FullContext.TENANT_A));

        Map<String, Object> one = bySubject(first);
        Map<String, Object> other = bySubject(second);

        assertThat(one.get("tenant_id")).isEqualTo(FullContext.TENANT_A);
        assertThat(other.get("tenant_id")).isEqualTo(FullContext.TENANT_B);
        assertThat(one.get("id")).isInstanceOf(Number.class).isNotEqualTo(999_999_999);
        assertThat(((Number) other.get("id")).longValue()).isGreaterThan(((Number) one.get("id")).longValue());
    }

    @Test
    @DisplayName("a read returns 20 by default, up to 100 on demand, and refuses any other size")
    void theSizeOfARead() {
        String marker = "depth-" + UUID.randomUUID();
        for (int i = 1; i <= 25; i++) {
            send(Map.of("subject", marker, "body", "message " + i));
        }

        assertThat(read("")).hasSize(20).last().extracting(n -> n.get("body")).isEqualTo("message 25");
        assertThat(read("?size=100")).filteredOn(n -> marker.equals(n.get("subject"))).hasSize(25)
                .first().extracting(n -> n.get("body")).isEqualTo("message 1");
        assertThat(read("?size=1")).hasSize(1);
        for (String size : List.of("0", "101", "-1", "ten")) {
            get("?size=" + size).expectStatus().isBadRequest();
        }
    }
}
