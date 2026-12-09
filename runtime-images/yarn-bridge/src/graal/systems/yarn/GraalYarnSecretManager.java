// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.security.token.SecretManager;

/**
 * Le gestionnaire de jetons du serveur RPC : un jeton n'est accepté (SASL TOKEN) que si sa signature
 * graal est bonne et qu'il n'a pas expiré ; son mot de passe se dérive de la clé. Le pont n'émet aucun
 * jeton lui-même : c'est graal-api qui les remet aux utilisateurs autorisés.
 */
public class GraalYarnSecretManager extends SecretManager<GraalYarnTokenIdentifier> {

    private final BridgeTokens tokens;

    public GraalYarnSecretManager(BridgeTokens tokens) {
        this.tokens = tokens;
    }

    @Override
    protected byte[] createPassword(GraalYarnTokenIdentifier identifier) {
        if (this.tokens == null) {
            throw new IllegalStateException("pont non configuré");
        }
        return this.tokens.password(identifier.getToken());
    }

    @Override
    public byte[] retrievePassword(GraalYarnTokenIdentifier identifier) throws InvalidToken {
        if (this.tokens == null) {
            throw new InvalidToken("pont YARN de graal non configuré (clé des jetons absente)");
        }
        BridgeTokens.Claims claims = this.tokens.verify(identifier.getToken(), System.currentTimeMillis() / 1000)
                .orElseThrow(() -> new InvalidToken("jeton de pont graal invalide ou expiré"));
        identifier.setIdentity(claims.identity);
        return this.tokens.password(identifier.getToken());
    }

    @Override
    public GraalYarnTokenIdentifier createIdentifier() {
        return new GraalYarnTokenIdentifier();
    }
}
