// SPDX-License-Identifier: Apache-2.0
package graal.systems.common;

import graal.systems.core.Blob;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.User;
import graal.systems.core.json.UserMixin;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.util.StreamUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.List;

public class CsvExporterTests {

    @Test
    public void test() throws Exception {
        CsvExporter csvExporter = new CsvExporter();

        // S1 : CsvExporter ne recopie plus les mixins d'un ObjectMapper par réflexion ; il reçoit
        // le configurateur et l'applique au constructeur du CsvMapper.
        csvExporter.configure(builder -> builder.addMixIn(User.class, UserMixin.class));

        User u1 = new User();
        u1.setId("test1");
        User u2 = new User();
        u2.setId("test2");

        Mono<Blob> blob = csvExporter.write(Flux.fromIterable(List.of(u1, u2)), User.class);

        Flux<DataBuffer> dataBuffer = blob.block().toDataBuffer();
        Mono<byte[]> bytes = dataBuffer
                .reduce(DataBuffer::write)
                .map(DataBuffer::asInputStream)
                .handle((in, sink) -> {
                    try {
                        sink.next(StreamUtils.copyToByteArray(in));
                    } catch (IOException e) {
                        sink.error(new RuntimeException(e));
                    }
                });
        System.err.println(new String(bytes.block()));
    }
}
