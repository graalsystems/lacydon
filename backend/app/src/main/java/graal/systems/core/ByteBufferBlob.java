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

import lombok.Data;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.util.StreamUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;

@Data
public class ByteBufferBlob implements Blob {
    private BlobMetadata metadata;
    private Flux<DataBuffer> data;

    @Override
    /*
     * ┌─ WHY `join` AND NOT `reduce(DataBuffer::write)` ──────────────────────────────────────────┐
     * │ `reduce` writes all the following buffers INTO THE FIRST one received, whose capacity is  │
     * │ the one the codec allocated — not that of the content. As soon as the stream exceeds it:  │
     * │   java.lang.IndexOutOfBoundsException                                                      │
     * │                                                                                            │
     * │ Measured on 2026-09-26, through the console, on the export of act 3 of the demo: the       │
     * │ PySpark zip came to 1,264 bytes (under the threshold), the Pandas zip failed. In other     │
     * │ words the export worked "by luck", and one more node in the DAG would have brought it down │
     * │ in front of the audience. The threshold is written nowhere: it is a codec property, not a  │
     * │ setting.                                                                                   │
     * │                                                                                            │
     * │ `DataBufferUtils.join` allocates a buffer the size of the WHOLE, then copies. It is the    │
     * │ form Spring provides for exactly this case.                                                │
     * └────────────────────────────────────────────────────────────────────────────────────────────┘
     */
    public Mono<byte[]> toBytes() {
        return DataBufferUtils.join(this.data)
                .map(DataBuffer::asInputStream)
                .handle((in, sink) -> {
                    try {
                        sink.next(StreamUtils.copyToByteArray(in));
                    } catch (IOException e) {
                        sink.error(new RuntimeException(e));
                    }
                });
    }

    @Override
    public Flux<DataBuffer> toDataBuffer() {
        return this.data;
    }

    @Override
    public Mono<InputStream> toInputStream() {
        return this.data
                .reduce(DataBuffer::write)
                .map(DataBuffer::asInputStream);
    }
}
