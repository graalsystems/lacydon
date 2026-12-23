// SPDX-License-Identifier: Apache-2.0
// Bootstrap program: a minimal Beam pipeline, compiled when the image is built so that the offline
// repository holds everything that compilation and the standalone jar require.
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
