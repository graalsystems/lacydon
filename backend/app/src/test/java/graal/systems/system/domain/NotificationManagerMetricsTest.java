package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.system.EventHubNotification;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.MailNotification;
import graal.systems.system.Notification;
import graal.systems.system.NotificationProcessor;
import graal.systems.system.WebHookNotification;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code graal.notifications.deliveries} on the manager side: an alert that no processor serves is
 * {@code unsupported}, a processor that throws is {@code failed} (or {@code unsupported} for a
 * disabled function) — and nothing propagates to the caller, as before.
 */
class NotificationManagerMetricsTest {

    /** Serves webhooks by throwing; Event Hubs by throwing "feature disabled". */
    static final class Throwing implements NotificationProcessor {
        @Override
        public List<Class> getSupportedNotificationTypes() {
            return List.of(WebHookNotification.class, EventHubNotification.class);
        }

        private static void fail(Notification n) {
            if (n instanceof EventHubNotification) {
                throw new FeatureDisabledException("eventhub");
            }
            throw new IllegalStateException("outage");
        }

        @Override
        public void onStart(Notification n, Tenant t, Job j, JobRun r) {
            fail(n);
        }

        @Override
        public void onStart(Notification n, Tenant t, Workflow w, WorkflowRun r) {
            fail(n);
        }

        @Override
        public void onSuccess(Notification n, Tenant t, Job j, JobRun r) {
            fail(n);
        }

        @Override
        public void onSuccess(Notification n, Tenant t, Workflow w, WorkflowRun r) {
            fail(n);
        }

        @Override
        public void onFailure(Notification n, Tenant t, Job j, JobRun r) {
            fail(n);
        }

        @Override
        public void onFailure(Notification n, Tenant t, Workflow w, WorkflowRun r) {
            fail(n);
        }
    }

    @Test
    @DisplayName("without a processor: unsupported; processor that throws: failed; feature disabled: unsupported")
    void managerOutcomes() {
        NotificationManager manager = new NotificationManager(List.of(new Throwing()), null);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        manager.setMeterRegistry(registry);

        manager.onFailure(List.of(new WebHookNotification(), new MailNotification(), new EventHubNotification()),
                new Tenant(), new Job(), new JobRun());
        manager.onSuccess((List<Notification>) null, new Tenant(), new Job(), new JobRun());

        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "webhook").tag("event", "failure")
                .tag("outcome", "failed").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "mail").tag("event", "failure")
                .tag("outcome", "unsupported").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "eventhub").tag("event", "failure")
                .tag("outcome", "unsupported").counter().count()).isEqualTo(1);
        assertThat(registry.getMeters()).hasSize(3);
    }
}
