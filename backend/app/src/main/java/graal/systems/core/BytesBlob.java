package graal.systems.core;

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

import lombok.AllArgsConstructor;
import lombok.Data;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

@Data
@AllArgsConstructor
public class BytesBlob implements Blob {
    private BlobMetadata metadata;
    private byte[] data;

    @Override
    public Mono<byte[]> toBytes() {
        return Mono.just(this.data);
    }

    @Override
    public Flux<DataBuffer> toDataBuffer() {
        DefaultDataBufferFactory factory = DefaultDataBufferFactory.sharedInstance;
        return Flux.just(factory.wrap(this.data));
    }

    @Override
    public Mono<InputStream> toInputStream() {
        return Mono.just(new ByteArrayInputStream(this.data));
    }
}
