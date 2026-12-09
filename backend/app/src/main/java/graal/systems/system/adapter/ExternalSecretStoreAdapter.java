package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SecretStoreConnection;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Un fournisseur de coffre externe (ADR 0095) : Azure Key Vault, HashiCorp Vault KV v2, AWS Secrets Manager. Un
 * quatrième se branche en implémentant ce port, rien d'autre.
 *
 * <p>Les échecs sont NOMMÉS : 400 {@code SECRET_STORE_INVALID} à la validation, 502 {@code SECRET_STORE_UNAVAILABLE}
 * (réseau, délai, 5xx, limitation), {@code SECRET_STORE_DENIED} (401/403) ou {@code SECRET_STORE_VALUE_MISSING} (404)
 * à l'appel. Jamais un identifiant dans un message.</p>
 */
public interface ExternalSecretStoreAdapter {

    /** {@code azure-key-vault}, {@code hashicorp-vault}, {@code aws-secrets-manager}. */
    String provider();

    /** Contrôle les paramètres et les identifiants SANS réseau ; 400 {@code SECRET_STORE_INVALID} sinon. */
    void validate(SecretStoreConnection connection);

    /** Les paramètres qui désignent LE coffre : en changer pendant que des valeurs y vivent les rendrait illisibles. */
    List<String> storeIdentity();

    /** Vrai si la connexion emprunte l'identité du pod graal-api (identité managée, chaîne par défaut). */
    boolean usesAmbientIdentity(SecretStoreConnection connection);

    /** Écrit (crée ou remplace) la valeur du secret {@code secretId}, rend sa référence dans le coffre. */
    Mono<String> write(SecretStoreConnection connection, String secretId, String value);

    Mono<String> read(SecretStoreConnection connection, String reference);

    /** Supprime la valeur ; une valeur déjà absente n'est pas une erreur. */
    Mono<Void> delete(SecretStoreConnection connection, String reference);

    /**
     * La sonde : écrit puis relit une valeur témoin ({@code <préfixe>-check}). Vault la supprime ensuite ; Azure et AWS
     * la gardent (leur suppression est douce : la recréer sous le même nom échouerait pendant la rétention).
     */
    Mono<Void> check(SecretStoreConnection connection);
}
