package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.TenantSchemas;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.util.stream.Stream;

/**
 * Where the lake's files are, and with which account graal-api erases them.
 *
 * <p>The place follows the catalog mode: the storage profile of Polaris in {@code rest} mode, the {@code warehouse} of the
 * JDBC catalog otherwise. The account is that of the same side, failing which the other one, on the same bucket.</p>
 *
 * @param account {@code null}: no storage account, nothing can be erased
 */
public record LakeStorage(String bucket, String keyPrefix, PolarisSettings.Storage account) {

    static LakeStorage of(PolarisSettings polaris, IcebergSettings warehouse, String warehouseRoleArn) {
        PolarisSettings.Storage st = polaris.storage();
        boolean ofPolaris = polaris.rest() && StringUtils.isNotBlank(st.bucket());
        // The authority, not the host: URI has none for a bucket name with an underscore.
        URI uri = StringUtils.isBlank(warehouse.warehouse()) ? null : URI.create(warehouse.warehouse());
        String bucket = ofPolaris ? st.bucket() : uri == null ? "" : StringUtils.defaultString(uri.getAuthority());
        String prefix = ofPolaris ? st.keyPrefix() : uri == null ? "" : uri.getPath();
        prefix = StringUtils.strip(StringUtils.defaultString(prefix), "/");

        PolarisSettings.Storage ofWarehouse = new PolarisSettings.Storage(bucket, prefix, warehouse.s3PublicEndpoint(),
                warehouse.s3Endpoint(), warehouse.s3Region(), warehouseRoleArn, warehouse.s3Endpoint(), warehouse.s3AccessKey(),
                warehouse.s3SecretKey());
        PolarisSettings.Storage ofCatalog = new PolarisSettings.Storage(bucket, prefix, st.endpoint(), st.endpointInternal(),
                st.region(), st.stsRoleArn(), st.stsEndpoint(), st.accessKey(), st.secretKey());
        PolarisSettings.Storage account = Stream.of(polaris.rest() ? ofCatalog : ofWarehouse, polaris.rest() ? ofWarehouse : ofCatalog)
                .filter(a -> a.credentialsPresent() && StringUtils.isNoneBlank(a.bucket(), a.internalEndpoint()))
                .findFirst().orElse(null);
        return new LakeStorage(bucket, prefix, account);
    }

    /** The purger of this storage, {@code null} without an account. */
    IcebergTablePurger purger(IcebergPurgeSettings settings) {
        return this.account == null ? null
                : new IcebergTablePurger(settings, this.bucket, this.keyPrefix, IcebergTablePurger.stsScoped(this.account));
    }

    /** {@code s3://<bucket>/[<prefix>/]t_<tenant>/}, slash included: computed from the id, never read. */
    String tenantLocation(String tenantId) {
        return "s3://" + this.bucket + "/" + (this.keyPrefix.isEmpty() ? "" : this.keyPrefix + "/") + TenantSchemas.of(tenantId) + "/";
    }
}
