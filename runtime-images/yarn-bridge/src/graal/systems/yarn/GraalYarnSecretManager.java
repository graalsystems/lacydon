// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.security.token.SecretManager;

/**
 * The token manager of the RPC server: a token is only accepted (SASL TOKEN) if its graal signature
 * is good and it has not expired; its password is derived from the key. The bridge issues no
 * token itself: graal-api hands them out to authorized users.
 */
public class GraalYarnSecretManager extends SecretManager<GraalYarnTokenIdentifier> {

    private final BridgeTokens tokens;

    public GraalYarnSecretManager(BridgeTokens tokens) {
        this.tokens = tokens;
    }

    @Override
    protected byte[] createPassword(GraalYarnTokenIdentifier identifier) {
        if (this.tokens == null) {
            throw new IllegalStateException("bridge not configured");
        }
        return this.tokens.password(identifier.getToken());
    }

    @Override
    public byte[] retrievePassword(GraalYarnTokenIdentifier identifier) throws InvalidToken {
        if (this.tokens == null) {
            throw new InvalidToken("graal YARN bridge not configured (token key missing)");
        }
        BridgeTokens.Claims claims = this.tokens.verify(identifier.getToken(), System.currentTimeMillis() / 1000)
                .orElseThrow(() -> new InvalidToken("invalid or expired graal bridge token"));
        identifier.setIdentity(claims.identity);
        return this.tokens.password(identifier.getToken());
    }

    @Override
    public GraalYarnTokenIdentifier createIdentifier() {
        return new GraalYarnTokenIdentifier();
    }
}
