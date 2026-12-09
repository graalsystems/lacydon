// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import graal.systems.core.FeatureDisabledException;
import graal.systems.system.AiNotification;
import graal.systems.system.Notification;
import graal.systems.system.Notifications;
import graal.systems.system.WebHookNotification;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A webhook of the SLA alert ({@code on_alert}) is signed and checked like the others. */
class NotificationSecretsTest {

    @Test
    void onAlertWebhooksAreCovered() {
        WebHookNotification alert = new WebHookNotification();
        alert.setUrl("https://hooks.example.org/sla");
        Notifications notifications = new Notifications();
        notifications.setOnFailure(List.<Notification>of(new WebHookNotification()));
        notifications.setOnAlert(List.<Notification>of(alert));

        assertThat(NotificationSecrets.webhooks(notifications)).hasSize(2).contains(alert);
    }

    @Test
    void aiOnAlertIsRefused() {
        Notifications notifications = new Notifications();
        notifications.setOnAlert(List.<Notification>of(new AiNotification()));

        StepVerifier.create(NotificationSecrets.refuseUnsupported(notifications))
                .expectError(FeatureDisabledException.class)
                .verify();
    }
}
