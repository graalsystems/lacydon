package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The warehouse bucket policy (ADR 0087 §6) is set with the facade's account, failing which with Polaris's; when neither
 * can, the reason names the setting that is missing. The storage is a stub that records who signs what.
 */
class LakeBucketPolicyTest {

    private HttpServer storage;
    private String endpoint;
    /** "path | authorization | body" of each request. */
    private final List<String> requests = new ArrayList<>();
    private int status = 204;

    @BeforeEach
    void start() throws IOException {
        this.storage = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.storage.createContext("/", ex -> {
            this.requests.add(ex.getRequestURI() + " | " + ex.getRequestHeaders().getFirst("Authorization") + " | "
                    + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(this.status, -1);
            ex.close();
        });
        this.storage.start();
        this.endpoint = "http://127.0.0.1:" + this.storage.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        this.storage.stop(0);
    }

    private LakeBucketPolicy policy(String engineKey, PolarisSettings.Mode mode, String polarisKey, String roleArn) {
        IcebergSettings engine = new IcebergSettings("jdbc:postgresql://db/iceberg", "", "", "graal", "s3://lake/", this.endpoint,
                "", "us-east-1", engineKey, engineKey, "");
        PolarisSettings polaris = new PolarisSettings(mode, "http://polaris:8181", "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("lake", "", this.endpoint, this.endpoint, "us-east-1", roleArn, "", polarisKey, polarisKey),
                false, false);
        return LakeBucketPolicy.of(new IcebergCatalogs(engine), polaris, new TenantS3Isolation(engine, roleArn, "lake"));
    }

    @Test
    @DisplayName("the engine's account first; without it, in rest mode, the Polaris account: the same policy")
    void whoSigns() {
        policy("ENGINE", PolarisSettings.Mode.REST, "POLARIS", "arn:x").run();
        LakeBucketPolicy fallback = policy("", PolarisSettings.Mode.REST, "POLARIS", "arn:x");
        assertThat(fallback.absence()).isEmpty();
        fallback.run();

        assertThat(this.requests).hasSize(2);
        assertThat(this.requests.get(0)).startsWith("/lake?policy").contains("Credential=ENGINE/");
        assertThat(this.requests.get(1)).startsWith("/lake?policy").contains("Credential=POLARIS/")
                .endsWith(TenantS3Isolation.bucketPolicy("lake"));
    }

    @Test
    @DisplayName("no account that can: said with the setting's name, and no attempt")
    void absenceIsNamed() {
        LakeBucketPolicy p = policy("", PolarisSettings.Mode.REST, "", "arn:x");

        assertThat(p.absence()).hasValueSatisfying(why -> assertThat(why).contains("GRAAL_ICEBERG_S3_ACCESS_KEY",
                "TRINO_S3_ACCESS_KEY_ID", "TRINO_S3_SECRET_ACCESS_KEY"));
        p.run();

        assertThat(policy("", PolarisSettings.Mode.JDBC, "POLARIS", "arn:x").absence())
                .as("jdbc mode: the Polaris account is not the bucket's").hasValueSatisfying(why -> assertThat(why).contains("GRAAL_ICEBERG_S3_ACCESS_KEY"));
        assertThat(policy("ENGINE", PolarisSettings.Mode.REST, "", "").absence())
                .hasValueSatisfying(why -> assertThat(why).contains("GRAAL_ICEBERG_STS_ROLE_ARN"));
        assertThat(this.requests).isEmpty();
    }

    @Test
    @DisplayName("the Polaris account is refused: the failure says what to set")
    void refusedToPolaris() {
        this.status = 403;

        assertThatThrownBy(policy("", PolarisSettings.Mode.REST, "POLARIS", "arn:x")::run)
                .hasMessageContaining("403").hasMessageContaining("GRAAL_ICEBERG_S3_ACCESS_KEY")
                .hasMessageContaining("TRINO_S3_SECRET_ACCESS_KEY");
    }

    @Test
    @DisplayName("a storage that knows no such policy (MinIO): the failure says so, and advises no other account")
    void notAcceptedByTheStorage() {
        this.status = 400;

        for (String engineKey : List.of("", "ENGINE")) {
            assertThatThrownBy(policy(engineKey, PolarisSettings.Mode.REST, "POLARIS", "arn:x")::run)
                    .hasMessageContaining("does not accept").hasMessageContaining("400").hasMessageNotContaining("GRAAL_ICEBERG_S3");
        }
    }
}
