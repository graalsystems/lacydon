package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Where the files of the lake are erased, and with which account, in each catalog mode. */
class LakeStorageTest {

    private static PolarisSettings polaris(PolarisSettings.Mode mode, String bucket, String key) {
        return new PolarisSettings(mode, "http://polaris:8181", "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage(bucket, "lake/", "", "http://polaris-s3", "us-east-1", "arn:polaris", "", key, key),
                false, false);
    }

    private static IcebergSettings warehouse(String key) {
        return new IcebergSettings("jdbc:postgresql://db/iceberg", "", "", "graal", "s3://warehouse-bucket/wh/", "http://engine-s3", "",
                "us-east-1", key, key, "");
    }

    @Test
    @DisplayName("jdbc mode: the warehouse, with its own account and STS role")
    void jdbc() {
        LakeStorage s = LakeStorage.of(polaris(PolarisSettings.Mode.JDBC, "polaris-bucket", "P"), warehouse("W"), "arn:warehouse");
        assertThat(s.tenantLocation("a-b")).isEqualTo("s3://warehouse-bucket/wh/t_a_b/");
        assertThat(s.account().accessKey()).isEqualTo("W");
        assertThat(s.account().internalEndpoint()).isEqualTo("http://engine-s3");
        assertThat(s.account().stsRoleArn()).isEqualTo("arn:warehouse");
    }

    @Test
    @DisplayName("jdbc mode: the bucket of the warehouse is read whatever its name, with or without a prefix")
    void warehouseBucket() {
        assertThat(at("s3://graal_lake/wh").tenantLocation("acme")).isEqualTo("s3://graal_lake/wh/t_acme/");
        assertThat(at("s3://graal_lake/wh").account().bucket()).isEqualTo("graal_lake");
        assertThat(at("s3://lake").tenantLocation("acme")).isEqualTo("s3://lake/t_acme/");
        assertThat(at("s3://lake/").tenantLocation("acme")).isEqualTo("s3://lake/t_acme/");
        assertThat(at("s3://lake/").bucket()).isEqualTo("lake");
    }

    private static LakeStorage at(String location) {
        IcebergSettings w = new IcebergSettings("jdbc:postgresql://db/iceberg", "", "", "graal", location, "http://engine-s3", "",
                "us-east-1", "W", "W", "");
        return LakeStorage.of(polaris(PolarisSettings.Mode.JDBC, "", ""), w, "");
    }

    @Test
    @DisplayName("rest mode: the storage profile of Polaris and its account")
    void rest() {
        LakeStorage s = LakeStorage.of(polaris(PolarisSettings.Mode.REST, "polaris-bucket", "P"), warehouse("W"), "arn:warehouse");
        assertThat(s.tenantLocation("acme")).isEqualTo("s3://polaris-bucket/lake/t_acme/");
        assertThat(s.account().accessKey()).isEqualTo("P");
        assertThat(s.account().stsRoleArn()).isEqualTo("arn:polaris");
    }

    @Test
    @DisplayName("the account of the other side stands in, on the same bucket; none: nothing is erased, the place is still known")
    void fallback() {
        LakeStorage s = LakeStorage.of(polaris(PolarisSettings.Mode.REST, "polaris-bucket", ""), warehouse("W"), "");
        assertThat(s.account().accessKey()).isEqualTo("W");
        assertThat(s.account().bucket()).isEqualTo("polaris-bucket");

        LakeStorage none = LakeStorage.of(polaris(PolarisSettings.Mode.JDBC, "", ""), warehouse(""), "");
        assertThat(none.account()).isNull();
        assertThat(none.purger(IcebergPurgeSettings.defaults())).isNull();
        assertThat(none.tenantLocation("acme")).isEqualTo("s3://warehouse-bucket/wh/t_acme/");
    }
}
