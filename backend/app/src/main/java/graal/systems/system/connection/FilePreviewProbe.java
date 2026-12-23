package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import org.springframework.stereotype.Component;

/** The preview of a file already read by the domain (S3 bucket): {@link FilePreviews}. */
@Component
public class FilePreviewProbe implements ConnectionProbeAdapter {

    @Override
    public boolean supports(String type) {
        return "file".equals(type);
    }

    @Override
    public ConnectionTestResult test(DataConnection connection, String secret) {
        throw new UnsupportedOperationException("test");
    }

    @Override
    public ConnectionInspection inspect(DataConnection connection, String secret, String object, int limit) {
        throw new UnsupportedOperationException("inspect");
    }

    @Override
    public ConnectionInspection preview(String name, byte[] content, int limit) {
        return FilePreviews.preview(name, content, limit);
    }
}
