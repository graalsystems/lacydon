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
     * ┌─ POURQUOI `join` ET NON `reduce(DataBuffer::write)` ──────────────────────────────────────┐
     * │ `reduce` ecrit tous les tampons suivants DANS LE PREMIER recu, dont la capacite est celle │
     * │ qu'a allouee le codec — pas celle du contenu. Des que le flux depasse cette capacite :    │
     * │   java.lang.IndexOutOfBoundsException                                                      │
     * │                                                                                            │
     * │ Mesure du 2026-09-26, par la console, sur l'export de l'acte 3 de la demonstration : le    │
     * │ zip PySpark passait a 1 264 octets (sous le seuil), le zip Pandas echouait. Autrement dit  │
     * │ l'export marchait « par chance », et un noeud de plus au DAG l'aurait fait tomber devant   │
     * │ le public. Le seuil n'est ecrit nulle part : c'est une propriete du codec, pas un reglage. │
     * │                                                                                            │
     * │ `DataBufferUtils.join` alloue un tampon a la taille du TOUT, puis recopie. C'est la forme  │
     * │ prevue par Spring pour exactement ce cas.                                                  │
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
