// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.io.Text;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.token.TokenIdentifier;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;

/**
 * The identifier of a bridge token in Hadoop’s RPC protocol: the graal token as is (a
 * {@link Text}). Its KIND is {@code RM_DELEGATION_TOKEN}: it is the one the YARN client selects
 * for {@code ApplicationClientProtocol} ({@code RMDelegationTokenSelector}), with the bridge’s
 * {@code host:port} service ({@code hadoop.security.token.service.use_ip=false}).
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
     * The YARN user: the graal identity of the payload. Read without verifying the signature — the server only
     * calls it after the SASL handshake, where {@link GraalYarnSecretManager#retrievePassword} has
     * verified it (a new instance is reread between the two).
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
