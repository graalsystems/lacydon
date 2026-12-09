// SPDX-License-Identifier: Apache-2.0
// Programme d'amorçage : de la même forme que ce que génère lowcode en mode flink (Table API, mode
// batch). Il sert à télécharger, au build de l'image, tout ce que `mvn package` demande.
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
