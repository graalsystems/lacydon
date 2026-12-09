package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * Les identifiants DÉRIVÉS d'un endpoint de serving (F7.4, ADR 0063), jamais stockés :
 * {@code HMAC-SHA256(GRAAL_SECRETS_SALT_KEY, "graal:endpoint:v1:<usage>:<locataire>:<endpoint>")}, en
 * base64url sans remplissage. Deux usages, deux valeurs :
 * <ul>
 *   <li>{@link Purpose#SERVE} : l'en-tête {@code Authorization: Bearer …} que le garde Envoy du pod exige,
 *       et que seul graal-api (le relais) présente ;</li>
 *   <li>{@link Purpose#MODEL} : ce que présente l'init {@code fetch-model} pour télécharger LE modèle de
 *       CET endpoint par {@code /serving/<locataire>/<endpoint>/model.zip}.</li>
 * </ul>
 *
 * <p>Comme l'identifiant d'outil d'un espace de travail (ADR 0028), la valeur est lisible dans la spec du
 * Deployment (réservée au SA graal-api) ; elle ne sert qu'avec un accès réseau au pod, que la NetworkPolicy
 * de l'endpoint ferme. Le sel est obligatoire au démarrage (coffre des locataires) : la fonction n'a pas
 * de cas « clé absente ».</p>
 */
public class EndpointKeys {

    public enum Purpose { SERVE, MODEL }

    private final byte[] secret;

    public EndpointKeys(String secret) {
        this.secret = (secret == null ? "" : secret).getBytes(StandardCharsets.UTF_8);
    }

    public boolean enabled() {
        return this.secret.length >= 16;
    }

    public String derive(Purpose purpose, String tenantId, String endpointId) {
        if (!enabled()) {
            throw new IllegalStateException("graal.secrets.salt-key absente : aucun identifiant d'endpoint ne se dérive");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.secret, "HmacSHA256"));
            byte[] digest = mac.doFinal(("graal:endpoint:v1:" + purpose.name().toLowerCase(java.util.Locale.ROOT)
                    + ":" + tenantId + ":" + endpointId).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Comparaison en temps constant ; une valeur absente ne correspond jamais. */
    public boolean matches(Purpose purpose, String tenantId, String endpointId, String presented) {
        if (presented == null || presented.isEmpty() || !enabled()) {
            return false;
        }
        return MessageDigest.isEqual(derive(purpose, tenantId, endpointId).getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }
}
