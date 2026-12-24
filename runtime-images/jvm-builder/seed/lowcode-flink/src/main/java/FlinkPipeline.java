// SPDX-License-Identifier: Apache-2.0
// Bootstrap program: of the same shape as what lowcode generates in flink mode (Table API, batch
// mode). It serves to download, when the image is built, everything that `mvn package` requires.
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.TableEnvironment;
import static org.apache.flink.table.api.Expressions.$;

public class FlinkPipeline {
    public static void main(String[] args) throws Exception {
        EnvironmentSettings settings = EnvironmentSettings.newInstance().inBatchMode().build();
        TableEnvironment tEnv = TableEnvironment.create(settings);
        tEnv.fromValues("to", "be", "or", "not", "to", "be").as("word")
                .groupBy($("word"))
                .select($("word"), $("word").count().as("n"))
                .execute()
                .print();
    }
}
