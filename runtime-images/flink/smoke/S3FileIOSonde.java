// SPDX-License-Identifier: Apache-2.0
/*
 * Le client S3 de S3FileIO (Iceberg 1.11.0), tel que le catalogue REST graal le construit (signature
 * déportée, aucune clé) : il doit s'instancier avec les jars de /opt/flink/lib. Le bundle AWS 1.12.0 ne
 * porte que le client HTTP apache5 ; sans apache-client, ClassNotFoundException au premier accès S3
 * (mesuré sur k3d le 2026-10-19). Aucun appel réseau : seule la construction est vérifiée.
 */
import java.util.HashMap;
import java.util.Map;

import org.apache.iceberg.aws.s3.S3FileIO;

public class S3FileIOSonde {
    public static void main(String[] args) {
        Map<String, String> p = new HashMap<>();
        p.put("s3.endpoint", "http://127.0.0.1:9");
        p.put("client.region", "us-east-1");
        p.put("s3.path-style-access", "true");
        p.put("s3.remote-signing-enabled", "true");
        p.put("s3.signer.uri", "http://127.0.0.1:9/iceberg/x");
        p.put("token", "jeton-factice");
        try (S3FileIO io = new S3FileIO()) {
            io.initialize(p);
            System.out.println("GRAAL_S3FILEIO " + io.client().serviceName());
        }
    }
}
