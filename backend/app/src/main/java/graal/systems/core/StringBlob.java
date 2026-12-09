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
import java.nio.charset.StandardCharsets;

@Data
@AllArgsConstructor
public class StringBlob implements Blob {
    private BlobMetadata metadata;
    private String data;

    @Override
    public Mono<byte[]> toBytes() {
        return Mono.just(this.data.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Flux<DataBuffer> toDataBuffer() {
        DefaultDataBufferFactory factory = DefaultDataBufferFactory.sharedInstance;
        return Flux.just(factory.wrap(this.data.getBytes(StandardCharsets.UTF_8)));
    }

    @Override
    public Mono<InputStream> toInputStream() {
        return Mono.just(new ByteArrayInputStream(this.data.getBytes(StandardCharsets.UTF_8)));
    }


}
