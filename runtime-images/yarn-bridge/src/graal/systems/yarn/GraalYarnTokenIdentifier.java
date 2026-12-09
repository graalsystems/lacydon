// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.io.Text;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.token.TokenIdentifier;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;

/**
 * L'identifiant d'un jeton de pont dans le protocole RPC de Hadoop : le jeton graal tel quel (un
 * {@link Text}). Sa SORTE est {@code RM_DELEGATION_TOKEN} : c'est celle que le client YARN sélectionne
 * pour {@code ApplicationClientProtocol} ({@code RMDelegationTokenSelector}), avec le service
 * {@code hôte:port} du pont ({@code hadoop.security.token.service.use_ip=false}).
 */
public class GraalYarnTokenIdentifier extends TokenIdentifier {

    public static final Text KIND = new Text("RM_DELEGATION_TOKEN");

    private String token = "";
    private String identity = "";

    public GraalYarnTokenIdentifier() {
    }

    public GraalYarnTokenIdentifier(String token, String identity) {
        this.token = token;
        this.identity = identity;
    }

    public String getToken() {
        return this.token;
    }

    void setIdentity(String identity) {
        this.identity = identity;
    }

    @Override
    public Text getKind() {
        return KIND;
    }

    /**
     * L'utilisateur YARN : l'identité graal de la charge. Lu sans vérifier la signature — le serveur ne
     * l'appelle qu'après la poignée de main SASL, où {@link GraalYarnSecretManager#retrievePassword} l'a
     * vérifiée (une nouvelle instance est relue entre les deux).
     */
    @Override
    public UserGroupInformation getUser() {
        String who = this.identity;
        if (who.isEmpty()) {
            who = BridgeTokens.unverifiedIdentity(this.token);
        }
        return UserGroupInformation.createRemoteUser(who.isEmpty() ? "graal-yarn" : who);
    }

    @Override
    public void write(DataOutput out) throws IOException {
        new Text(this.token).write(out);
    }

    @Override
    public void readFields(DataInput in) throws IOException {
        Text t = new Text();
        t.readFields(in);
        this.token = t.toString();
    }
}
