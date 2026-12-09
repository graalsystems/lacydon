// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.io.DataOutputBuffer;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.security.Credentials;
import org.apache.hadoop.security.token.Token;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Écrit un fichier de jetons Hadoop pour un jeton de pont (bancs et smoke ; en production c'est graal-api
 * qui le rend, dans {@code GET /bridges/{id}}). Usage :
 * {@code TokenTool <fichier> <service hôte:port> <locataire> <pont> <projet> <identité> <durée s>}, clé dans
 * {@code GRAAL_YARN_TOKEN_KEY} ; ou {@code TokenTool --token <jeton> <fichier> <service>}.
 */
public final class TokenTool {

    private TokenTool() {
    }

    static byte[] identifierBytes(String token) throws java.io.IOException {
        DataOutputBuffer out = new DataOutputBuffer();
        new Text(token).write(out);
        byte[] b = new byte[out.getLength()];
        System.arraycopy(out.getData(), 0, b, 0, out.getLength());
        return b;
    }

    /** Le même jeton deux fois : pour le RM ({@code RM_DELEGATION_TOKEN}) et pour l'historique
     *  ({@code MR_DELEGATION_TOKEN}, service {@code hôte:10020}). */
    public static void write(String token, byte[] password, String file, String service) throws Exception {
        String host = service.substring(0, service.lastIndexOf(':'));
        Token<GraalYarnTokenIdentifier> t = new Token<>(identifierBytes(token), password, GraalYarnTokenIdentifier.KIND,
                new Text(service));
        Token<GraalYarnTokenIdentifier> h = new Token<>(identifierBytes(token), password, new Text("MR_DELEGATION_TOKEN"),
                new Text(host + ":" + System.getenv().getOrDefault("GRAAL_YARN_HISTORY_PORT", "10020")));
        Credentials creds = new Credentials();
        creds.addToken(new Text("graal-yarn-bridge"), t);
        creds.addToken(new Text("graal-yarn-history"), h);
        creds.writeTokenStorageFile(new Path("file://" + file), new Configuration());
    }

    public static void main(String[] args) throws Exception {
        byte[] key = System.getenv().getOrDefault("GRAAL_YARN_TOKEN_KEY", "").getBytes(StandardCharsets.UTF_8);
        BridgeTokens tokens = new BridgeTokens(key);
        if (args.length == 3 && args[0].equals("--token")) {
            System.exit(1);
        }
        if (args.length != 7) {
            System.err.println("usage : TokenTool <fichier> <hôte:port> <locataire> <pont> <projet> <identité> <durée s>");
            System.exit(2);
        }
        long exp = System.currentTimeMillis() / 1000 + Long.parseLong(args[6]);
        String token = tokens.mint(args[2], args[3], args[4], args[5], exp, UUID.randomUUID().toString());
        write(token, tokens.password(token), args[0], args[1]);
        System.out.println("fichier de jetons écrit : " + args[0]);
    }
}
