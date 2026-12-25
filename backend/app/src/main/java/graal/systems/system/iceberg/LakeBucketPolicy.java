package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.Optional;

/**
 * Who puts the warehouse bucket policy (ADR 0087 §6) back at each reconciliation pass.
 *
 * <p>The account of the engine first ({@code graal.iceberg.s3-*}): it is the facade's, the policy's author since ADR 0029,
 * and a storage lets the OWNER of a bucket set its policy. Without it, in {@code rest} mode, Polaris's account on the
 * same bucket, which the storage may or may not allow. The policy is the same either way.</p>
 */
public class LakeBucketPolicy implements Runnable {

    private static final String SETTINGS = "GRAAL_ICEBERG_S3_ACCESS_KEY and GRAAL_ICEBERG_S3_SECRET_KEY (with the chart: the keys "
            + "TRINO_S3_ACCESS_KEY_ID and TRINO_S3_SECRET_ACCESS_KEY of the application's Secret; account of the bucket's owner)";

    private final TenantS3Isolation isolation;
    private final String absence;
    private final boolean ofPolaris;

    private LakeBucketPolicy(TenantS3Isolation isolation, String absence, boolean ofPolaris) {
        this.isolation = isolation;
        this.absence = absence;
        this.ofPolaris = ofPolaris;
    }

    /** {@code facade}: the isolation of the facade, {@code null} without a JDBC catalog. */
    static LakeBucketPolicy of(IcebergCatalogs catalogs, PolarisSettings polaris, TenantS3Isolation facade) {
        PolarisSettings.Storage st = polaris.storage();
        IcebergSettings engine = catalogs.settings;
        if (facade != null && StringUtils.isNoneBlank(engine.s3AccessKey(), engine.s3SecretKey())) {
            return facade.configured() ? new LakeBucketPolicy(facade, null, false) : absent("GRAAL_ICEBERG_STS_ROLE_ARN is empty");
        }
        if (polaris.rest() && st.credentialsPresent() && StringUtils.isNoneBlank(st.bucket(), st.internalEndpoint())) {
            TenantS3Isolation isolation = new TenantS3Isolation(new IcebergSettings("", "", "", engine.catalogName(),
                    "s3://" + st.bucket() + "/", st.internalEndpoint(), st.endpoint(), StringUtils.defaultIfBlank(st.region(), "us-east-1"),
                    st.accessKey(), st.secretKey(), ""), st.stsRoleArn(), st.bucket());
            return isolation.configured() ? new LakeBucketPolicy(isolation, null, true)
                    : absent("GRAAL_ICEBERG_POLARIS_STORAGE_STS_ROLE_ARN is empty");
        }
        // Neither a facade nor a rest catalog: nothing that this policy would protect.
        if (facade == null && !polaris.rest()) {
            return absent(null);
        }
        return absent("no S3 account: set " + SETTINGS);
    }

    private static LakeBucketPolicy absent(String why) {
        return new LakeBucketPolicy(null, why, false);
    }

    /** Why the policy is not set on this installation; empty if it is, or if there is nothing to protect. */
    Optional<String> absence() {
        return Optional.ofNullable(this.absence);
    }

    /** Sets the policy, or checks it again (every hour). BLOCKING. */
    @Override
    public void run() {
        if (this.isolation == null) {
            return;
        }
        try {
            this.isolation.ensureBucketPolicy();
        } catch (S3Exception e) {
            if (e.statusCode() == 400 || e.statusCode() == 501) {
                // MinIO knows neither the ACLs nor the conditions on them: another account would be answered the same.
                throw new IllegalStateException("this storage does not accept such a policy, whoever sets it (HTTP " + e.statusCode() + ", " + e.getMessage() + ")", e);
            }
            if (!this.ofPolaris) {
                throw e;
            }
            throw new IllegalStateException("refused to Polaris's account (HTTP " + e.statusCode() + ", " + e.getMessage() + "): set " + SETTINGS, e);
        }
    }
}
