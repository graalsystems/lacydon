package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.security.Credentials;
import org.apache.hadoop.security.token.Token;
import org.apache.hadoop.security.token.delegation.AbstractDelegationTokenIdentifier;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Slf4j
public class HadoopUtils {
    public static byte[] getMetastoreCredentials(String token) {
        Credentials credentials = new Credentials();
        credentials.addToken(
                DelegationTokenIdentifier.HIVE_DELEGATION_KIND,
                new Token<>(("urn:metastore:" + token).getBytes(StandardCharsets.UTF_8),
                        "ignored".getBytes(StandardCharsets.UTF_8),
                        DelegationTokenIdentifier.HIVE_DELEGATION_KIND,
                        new Text("GRAALSYSTEMS"))
        );

        log.info("Using metastore credentials: {}", credentials.getAllTokens());

        ByteArrayOutputStream serializedCredentials = new ByteArrayOutputStream();
        try {
            credentials.writeTokenStorageToStream(new DataOutputStream(serializedCredentials), Credentials.SerializedFormat.WRITABLE);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return serializedCredentials.toByteArray();
    }

    public static class DelegationTokenIdentifier extends AbstractDelegationTokenIdentifier {
        public static final Text HIVE_DELEGATION_KIND = new Text("HIVE_DELEGATION_TOKEN");

        public DelegationTokenIdentifier() {
        }

        public DelegationTokenIdentifier(Text owner, Text renewer, Text realUser) {
            super(owner, renewer, realUser);
        }

        public Text getKind() {
            return HIVE_DELEGATION_KIND;
        }
    }
}
