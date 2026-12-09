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
     * Construit le {@code CsvMapper} à partir de la MÊME configuration que le mapper JSON.
     * <p>
     * S1 : avant la montée, cette méthode prenait l'{@code ObjectMapper} de l'application et
     * recopiait ses mixins par <b>réflexion sur les champs privés de Jackson</b>
     * ({@code ObjectMapper._mixIns}, {@code SimpleMixInResolver._localMixIns},
     * {@code ClassKey._class}). En Jackson 3 ce n'est plus seulement sale, c'est impossible :
     * {@code ObjectMapper} est immuable et {@code SimpleMixInResolver} n'existe plus.
     * <p>
     * On prend donc directement le configurateur du service (le même
     * {@code XxxCoreJacksonConfigurer::configure} que celui posé sur le mapper JSON) et on
     * l'applique au constructeur du {@code CsvMapper}. Le résultat est celui que la réflexion
     * cherchait à obtenir, sans réflexion — et les modules sont découverts par
     * {@code findAndAddModules()} au lieu d'être filtrés à la main.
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
