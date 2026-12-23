// SPDX-License-Identifier: Apache-2.0
package graal.systems.common;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.dataformat.csv.CsvMapper;
import tools.jackson.dataformat.csv.CsvSchema;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.util.Locale;
import java.util.function.Consumer;

@Service
public class CsvExporter {

    private CsvMapper csvMapper;

    /**
     * Builds the {@code CsvMapper} from the SAME configuration as the JSON mapper.
     * <p>
     * S1: before the upgrade, this method took the application's {@code ObjectMapper} and
     * copied its mixins by <b>reflection on Jackson's private fields</b>
     * ({@code ObjectMapper._mixIns}, {@code SimpleMixInResolver._localMixIns},
     * {@code ClassKey._class}). In Jackson 3 this is no longer just dirty, it is impossible:
     * {@code ObjectMapper} is immutable and {@code SimpleMixInResolver} no longer exists.
     * <p>
     * So the service's configurator is taken directly (the same
     * {@code XxxCoreJacksonConfigurer::configure} as the one set on the JSON mapper) and
     * applied to the {@code CsvMapper} builder. The result is what the reflection
     * was trying to obtain, without reflection — and modules are discovered by
     * {@code findAndAddModules()} instead of being filtered by hand.
     */
    public void configure(Consumer<MapperBuilder<?, ?>> configurateur) {
        CsvMapper.Builder builder = CsvMapper.builder();
        builder.findAndAddModules();
        configurateur.accept(builder);
        this.csvMapper = builder.build();
    }

    public <T> Mono<Blob> write(Flux<T> flux, Class<T> clazz) {

        return flux
                .collectList()
                .handle((list, sink) -> {

                    CsvSchema schema = this.csvMapper.schemaFor(clazz);

                    schema = schema
                            .withColumnSeparator(',')
                            .withQuoteChar('\"')
                            .withLineSeparator("\n")
                            .withAllowComments(true)
                            .withHeader()
                    ;

                    byte[] bytes;
                    try {
                        bytes = this.csvMapper.writer(schema)
                                .writeValueAsBytes(list);
                    } catch (JacksonException e) {
                        sink.error(new RuntimeException(e));
                        return;
                    }

                    ByteBufferBlob blob = new ByteBufferBlob();

                    BlobMetadata metadata = new BlobMetadata();
                    metadata.setFilename(clazz.getName().toLowerCase(Locale.ROOT) + ".csv");
                    metadata.setContentType(MimeType.valueOf("application/octet-stream"));
                    metadata.setSize(Long.valueOf(bytes.length));
                    blob.setMetadata(metadata);

                    DataBufferFactory factory = DefaultDataBufferFactory.sharedInstance;

                    Flux<DataBuffer> dataBufferFlux = DataBufferUtils.readInputStream(() -> new ByteArrayInputStream(bytes), factory, 32 * 1024 * 1024);
                    blob.setData(dataBufferFlux);

                    sink.next(blob);
                });
    }
}
