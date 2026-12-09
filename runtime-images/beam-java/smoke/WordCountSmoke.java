// SPDX-License-Identifier: Apache-2.0
// Pipeline de test du smoke de runtime-images/beam-java (compilé par smoke.sh contre /opt/beam/lib,
// jamais embarqué dans l'image) : compte les mots d'un fichier et écrit « mot:n » dans un fichier.
import java.util.Arrays;

import org.apache.beam.sdk.Pipeline;
import org.apache.beam.sdk.io.TextIO;
import org.apache.beam.sdk.options.PipelineOptions;
import org.apache.beam.sdk.options.PipelineOptionsFactory;
import org.apache.beam.sdk.options.Validation;
import org.apache.beam.sdk.transforms.Count;
import org.apache.beam.sdk.transforms.Filter;
import org.apache.beam.sdk.transforms.FlatMapElements;
import org.apache.beam.sdk.transforms.MapElements;
import org.apache.beam.sdk.values.KV;
import org.apache.beam.sdk.values.TypeDescriptors;

public class WordCountSmoke {
    public interface Options extends PipelineOptions {
        @Validation.Required
        String getInputFile();

        void setInputFile(String value);

        @Validation.Required
        String getOutput();

        void setOutput(String value);
    }

    public static void main(String[] args) {
        Options options = PipelineOptionsFactory.fromArgs(args).withValidation().as(Options.class);
        Pipeline p = Pipeline.create(options);
        p.apply(TextIO.read().from(options.getInputFile()))
                .apply(FlatMapElements.into(TypeDescriptors.strings())
                        .via((String line) -> Arrays.asList(line.split("\\s+"))))
                .apply(Filter.by((String w) -> !w.isEmpty()))
                .apply(Count.perElement())
                .apply(MapElements.into(TypeDescriptors.strings())
                        .via((KV<String, Long> kv) -> kv.getKey() + ":" + kv.getValue()))
                .apply(TextIO.write().to(options.getOutput()).withoutSharding());
        p.run().waitUntilFinish();
    }
}
