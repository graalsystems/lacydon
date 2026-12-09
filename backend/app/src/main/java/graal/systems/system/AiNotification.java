// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

/**
 * Le type de notification {@code ai} du contrat (Azure Log Analytics, {@code AzureLogAnalyticsNotification}).
 * Jamais implémenté, ni dans le legacy ni ici : le déclarer dans un job ou un workflow répond
 * <strong>501 {@code feature_disabled}</strong> (2026-10-19), au lieu d'un refus de désérialisation
 * qui ne disait pas pourquoi. La classe n'existe que pour reconnaître le type.
 */
@Data
public class AiNotification implements Notification {
    /** La clé partagée de l'espace Log Analytics : jamais gardée, jamais journalisée. */
    @lombok.ToString.Exclude
    private String key;
}
