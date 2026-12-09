package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.regex.Pattern;

/**
 * Le canal de diffusion ENTRE répliques de {@code graal-api} (audit R3.6) : ce qu'une réplique
 * publie, toutes le reçoivent — elle-même comprise.
 *
 * <p>Implémentation de production : {@link PostgresReplicaBus}, {@code LISTEN}/{@code NOTIFY} de la
 * base que l'application utilise déjà — aucun composant nouveau (ni Redis, ni courtier). Repli :
 * {@link LocalReplicaBus}, en mémoire, qui ne vaut que pour UNE réplique.</p>
 *
 * <h2>Ce que ce canal n'est pas</h2>
 * <ul>
 *   <li><strong>pas durable</strong> : un message publié pendant qu'une réplique n'écoute pas (base
 *       injoignable, redémarrage) est perdu pour elle. Ce qui doit survivre vit en base (la boîte de
 *       notifications) ; le canal ne fait que dire « regarde ». À la reconnexion, chaque abonné
 *       reçoit {@link #RESYNC} : à lui de se resynchroniser (vider un cache, relire) ;</li>
 *   <li><strong>pas un transport de données</strong> : la charge utile d'un {@code NOTIFY} est
 *       bornée à {@link #MAX_PAYLOAD_BYTES} octets. On publie un identifiant, jamais un document.</li>
 * </ul>
 */
public interface ReplicaBus {

    /** Reçu par chaque abonné quand l'écoute reprend après une coupure : des messages ont pu être perdus. */
    String RESYNC = "*";

    /** {@code NOTIFY} refuse au-delà de 8000 octets ; on garde une marge. */
    int MAX_PAYLOAD_BYTES = 7900;

    /** Un nom de canal est un identifiant PostgreSQL non quoté : il entre tel quel dans {@code LISTEN}. */
    Pattern CHANNEL = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /** Publie {@code payload} sur {@code channel}, vers toutes les répliques. */
    Mono<Void> publish(String channel, String payload);

    /**
     * Les messages de {@code channel}, à partir du moment où l'écoute est effective. Flux chaud :
     * on ne reçoit que ce qui est publié après l'abonnement.
     */
    Flux<String> listen(String channel);

    /** Se termine quand {@code channel} est effectivement écouté par cette réplique. */
    Mono<Void> listening(String channel);

    static String checkChannel(String channel) {
        if (channel == null || !CHANNEL.matcher(channel).matches()) {
            throw new IllegalArgumentException("nom de canal invalide : " + channel);
        }
        return channel;
    }
}
