// SPDX-License-Identifier: Apache-2.0
/*
 * The S3 client of S3FileIO (Iceberg 1.12.0), as the graal REST catalog builds it (delegated
 * signing, no key): it must instantiate with the jars of /opt/flink/lib. The AWS bundle only carries the
 * apache5 HTTP client: code of another Iceberg version looks for a class it does not have, and fails on the
 * first S3 access (measured on k3d on 2026-10-19). No network call: only the construction is checked.
 */
import java.util.HashMap;
import java.util.Map;

import org.apache.iceberg.aws.s3.S3FileIO;

public class S3FileIOProbe {
    public static void main(String[] args) {
        Map<String, String> p = new HashMap<>();
        p.put("s3.endpoint", "http://127.0.0.1:9");
        p.put("client.region", "us-east-1");
        p.put("s3.path-style-access", "true");
        p.put("s3.remote-signing-enabled", "true");
        p.put("signer.uri", "http://127.0.0.1:9/iceberg/x");
        p.put("signer.endpoint", "v1/aws/s3/sign");
        p.put("token", "token-dummy");
        try (S3FileIO io = new S3FileIO()) {
            io.initialize(p);
            System.out.println("GRAAL_S3FILEIO " + io.client().serviceName());
        }
    }
}
