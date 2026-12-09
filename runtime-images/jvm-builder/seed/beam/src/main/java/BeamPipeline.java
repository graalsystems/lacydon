// SPDX-License-Identifier: Apache-2.0
// Programme d'amorçage : un pipeline Beam minimal, compilé au build de l'image pour que le dépôt
// hors ligne contienne tout ce que demandent la compilation et le jar autonome.
import java.util.Arrays;

import org.apache.beam.sdk.Pipeline;
import org.apache.beam.sdk.options.PipelineOptionsFactory;
import org.apache.beam.sdk.transforms.Count;
import org.apache.beam.sdk.transforms.Create;
import org.apache.beam.sdk.transforms.MapElements;
import org.apache.beam.sdk.values.KV;
import org.apache.beam.sdk.values.TypeDescriptors;

public class BeamPipeline {
    public static void main(String[] args) {
        Pipeline p = Pipeline.create(PipelineOptionsFactory.fromArgs(args).create());
        p.apply(Create.of(Arrays.asList("to", "be", "or", "not", "to", "be")))
                .apply(Count.perElement())
                .apply(MapElements.into(TypeDescriptors.strings())
                        .via((KV<String, Long> kv) -> kv.getKey() + ":" + kv.getValue()));
        p.run().waitUntilFinish();
    }
}
