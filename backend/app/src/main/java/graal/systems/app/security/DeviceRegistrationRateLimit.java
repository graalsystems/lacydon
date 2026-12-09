package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Limite de DÉBIT de la route publique {@code POST /api/v1/devices} (ADR 0027 M7, revue sécurité du
 * 2026-10-01 point 4 ; dette 32 de {@code backend/CLAUDE.md}). Chaque tentative coûte une lecture
 * PKCS#12 et des requêtes en base ; sans jeton, rien d'autre ne la borne.
 *
 * <p>Fenêtre fixe d'une minute, {@code graal.security.device-registration.max-attempts-per-minute}
 * tentatives par adresse (défaut 10), 429 au-delà. L'adresse est <strong>{@code X-Real-IP}</strong>,
 * que NGINX écrase avec l'adresse réelle — jamais {@code X-Forwarded-For[0]}, fourni par l'appelant
 * (règle 10). Sans {@code X-Real-IP} (accès direct, poste de développement), PAS l'adresse de la
 * connexion : le {@code ForwardedHeaderTransformer} la réécrit depuis {@code X-Forwarded-For} AVANT
 * les filtres (et retire l'en-tête), un appelant pourrait donc changer de compartiment à chaque
 * requête. Toutes ces requêtes partagent un seul compartiment, « non identifiée ».</p>
 *
 * <h2>Compteurs PAR RÉPLIQUE, et c'est assumé (audit R3.6)</h2>
 * <p>Les compteurs sont en mémoire, propres au pod. À N répliques derrière le Service, une adresse
 * obtient donc jusqu'à N × {@code max-attempts-per-minute} tentatives par minute (20 à deux
 * répliques, au défaut). Ce n'est pas le contrôle d'accès — c'est la signature de l'enrôlement, et
 * l'usage unique par {@code delete … returning}, en base, qui le sont : la limite ne borne que le
 * COÛT (lecture PKCS#12, requêtes) d'un balayage. Doubler ce coût reste borné, et la passer en base
 * ajouterait une écriture par tentative sur la route publique — exactement ce qu'elle protège. Qui
 * veut la borne exacte divise la valeur par le nombre de répliques.</p>
 *
 * <h2>IPv6 par /64, et un plafond global (dette 40, point 4, 2026-10-02)</h2>
 * <p>Une IPv6 se compte par son préfixe <strong>/64</strong> : un abonné en reçoit au moins un, et
 * changer d'adresse dans son /64 ne change plus de compartiment. Une IPv4 mappée ({@code ::ffff:a.b.c.d})
 * compte comme l'IPv4. Une valeur illisible tombe dans le compartiment « non identifiée ».</p>
 * <p>Au-dessus, un <strong>plafond global</strong>
 * ({@code graal.security.device-registration.max-attempts-per-minute-global}, défaut 100) borne un
 * balayage réparti sur beaucoup d'adresses. Seules les tentatives admises par leur compartiment le
 * consomment : une adresse seule n'épuise jamais plus que sa part, le plafond ne devient pas un
 * déni de service à une seule source.</p>
 *
 * <p>Le mécanisme est commun aux routes publiques depuis le 2026-10-06 : {@link PublicPostRateLimit}.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeviceRegistrationRateLimit extends PublicPostRateLimit {

    public static final int DEFAULT_MAX_ATTEMPTS_PER_MINUTE = 10;
    public static final int DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE = 100;

    DeviceRegistrationRateLimit(int maxAttempts) {
        this(maxAttempts, DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE);
    }

    @Autowired
    public DeviceRegistrationRateLimit(
            @Value("${graal.security.device-registration.max-attempts-per-minute:" + DEFAULT_MAX_ATTEMPTS_PER_MINUTE + "}") int maxAttempts,
            @Value("${graal.security.device-registration.max-attempts-per-minute-global:" + DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE + "}") int maxGlobalAttempts) {
        // ADR 0085 §7 : POST /api/v1/edge/enroll partage le budget de POST /api/v1/devices.
        super(DeviceRegistrationBodyLimit.PATHS, maxAttempts, maxGlobalAttempts);
    }
}
