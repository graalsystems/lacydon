// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

/**
 * The {@code ai} notification type of the contract (Azure Log Analytics, {@code AzureLogAnalyticsNotification}).
 * Never implemented, neither in the legacy nor here: declaring it in a job or a workflow answers
 * <strong>501 {@code feature_disabled}</strong> (2026-10-19), instead of a deserialization refusal
 * that did not say why. The class exists only to recognize the type.
 */
@Data
public class AiNotification implements Notification {
    /** The shared key of the Log Analytics workspace: never kept, never logged. */
    @lombok.ToString.Exclude
    private String key;
}
