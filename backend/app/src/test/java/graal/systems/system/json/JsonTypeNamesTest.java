package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.AirflowOptions;
import graal.systems.system.BashOptions;
import graal.systems.system.ConditionTask;
import graal.systems.system.DaskOptions;
import graal.systems.system.DatabaseMigrationOptions;
import graal.systems.system.DbtOptions;
import graal.systems.system.DockerOptions;
import graal.systems.system.EndTask;
import graal.systems.system.ErrorTask;
import graal.systems.system.FlinkOptions;
import graal.systems.system.HadoopOptions;
import graal.systems.system.JobTask;
import graal.systems.system.JupyterOptions;
import graal.systems.system.KnimeOptions;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.MxnetOptions;
import graal.systems.system.Options;
import graal.systems.system.PythonOptions;
import graal.systems.system.PytorchOptions;
import graal.systems.system.RayOptions;
import graal.systems.system.RuntimeOptions;
import graal.systems.system.SASOptions;
import graal.systems.system.ScriptTask;
import graal.systems.system.SparkOptions;
import graal.systems.system.StartTask;
import graal.systems.system.Task;
import graal.systems.system.TensorflowOptions;
import graal.systems.system.TimeTask;
import graal.systems.system.WorkflowTask;
import graal.systems.system.XgboostOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JsonTypeNames} returns the name that Jackson writes in the {@code type} field — not a name
 * computed on the side: the templates compare this name, it must be THE contract's one.
 */
class JsonTypeNamesTest {

    private static final JsonMapper MAPPER = mapper();

    private static JsonMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @Test
    @DisplayName("each registered options type carries the name that Jackson serializes")
    void everyRegisteredOptionsTypeMatchesJackson() {
        List<Options> registered = List.of(new DatabaseMigrationOptions(), new SparkOptions(), new KnimeOptions(),
                new PythonOptions(), new DaskOptions(), new BashOptions(), new SASOptions(), new HadoopOptions(),
                new RuntimeOptions(), new TensorflowOptions(), new XgboostOptions(), new PytorchOptions(),
                new MxnetOptions(), new FlinkOptions(), new DbtOptions(), new LowCodeOptions(), new RayOptions(),
                new DockerOptions(), new graal.systems.system.SpringBatchOptions(),
                new graal.systems.system.SpringCloudDataFlowOptions(), new graal.systems.system.PekkoOptions(),
                new graal.systems.system.ApacheHadoopOptions(), new graal.systems.system.MapReduceOptions(),
                new graal.systems.system.BeamOptions(), new graal.systems.system.PulsarJobOptions(),
                new graal.systems.system.HiveOptions(), new graal.systems.system.SqoopOptions(),
                new AirflowOptions(), new graal.systems.system.SqlOptions(), new graal.systems.system.HadoopAssessOptions(), new graal.systems.system.HdfsCopyOptions(), new graal.systems.system.IcebergMigrationOptions(), new graal.systems.system.CompareOptions(), new graal.systems.system.KafkaMirrorOptions(), new graal.systems.system.DltOptions(), new graal.systems.system.DbmateOptions());
        for (Options options : registered) {
            JsonNode json = MAPPER.valueToTree(options);
            assertThat(JsonTypeNames.of(options)).as(options.getClass().getSimpleName())
                    .isEqualTo(json.get("type").asString());
        }
    }

    @Test
    @DisplayName("each registered task type carries the name that Jackson serializes")
    void everyRegisteredTaskTypeMatchesJackson() {
        List<Task> registered = List.of(new ScriptTask(), new JobTask(), new WorkflowTask(), new ConditionTask(),
                new EndTask(), new StartTask(), new ErrorTask(), new TimeTask());
        for (Task task : registered) {
            JsonNode json = MAPPER.valueToTree(task);
            assertThat(JsonTypeNames.of(task)).as(task.getClass().getSimpleName())
                    .isEqualTo(json.get("type").asString());
        }
    }

    @Test
    @DisplayName("ADR 0110: a dlt job deserializes (git repository, bindings) and reads back under the contract names")
    void dltRoundTrip() {
        Options read = MAPPER.readValue("{\"type\":\"dlt\",\"instance_type\":\"t\",\"repository\":{\"type\":\"git\","
                + "\"url\":\"https://git.example.com/c360.git\",\"revision\":\"main\"},\"project_dir\":\"extract\","
                + "\"python_path\":\"extract/src\",\"module\":\"pipelines.entra\",\"parameters\":[\"--since\",\"7\"],"
                + "\"pipeline_name\":\"entra\",\"connection_bindings\":[{\"connection_id\":\"c1\",\"role\":\"destination\","
                + "\"prefix\":\"DESTINATION__POSTGRES\"}]}", Options.class);
        assertThat(read).isInstanceOfSatisfying(graal.systems.system.DltOptions.class, o -> {
            assertThat(o.getRepository().getUrl()).isEqualTo("https://git.example.com/c360.git");
            assertThat(o.getProjectDir()).isEqualTo("extract");
            assertThat(o.getPythonPath()).isEqualTo("extract/src");
            assertThat(o.getModule()).isEqualTo("pipelines.entra");
            assertThat(o.getParameters()).containsExactly("--since", "7");
            assertThat(o.getPipelineName()).isEqualTo("entra");
            assertThat(o.getConnectionBindings()).singleElement().satisfies(b -> assertThat(b.getPrefix()).isEqualTo("DESTINATION__POSTGRES"));
        });
        JsonNode back = MAPPER.valueToTree(read);
        assertThat(back.get("type").asString()).isEqualTo("dlt");
        assertThat(back.get("python_path").asString()).isEqualTo("extract/src");
        assertThat(back.get("repository").get("type").asString()).isEqualTo("git");
        assertThat(back.has("pythonPath")).isFalse();
    }

    @Test
    @DisplayName("ADR 0105, lot H6: a hadoop-assess job deserializes and reads back under the contract names")
    void hadoopAssessRoundTrip() {
        Options read = MAPPER.readValue("{\"type\":\"hadoop-assess\",\"instance_type\":\"t\",\"resource_manager_connection_id\":\"rm\","
                + "\"hdfs_connection_id\":\"nn\",\"hdfs_paths\":[\"/data\"],\"window_days\":7,\"max_applications\":50}", Options.class);
        assertThat(read).isInstanceOfSatisfying(graal.systems.system.HadoopAssessOptions.class, o -> {
            assertThat(o.getResourceManagerConnectionId()).isEqualTo("rm");
            assertThat(o.getHdfsPaths()).containsExactly("/data");
            assertThat(o.getWindowDays()).isEqualTo(7);
            assertThat(o.getMaxApplications()).isEqualTo(50);
        });
        JsonNode back = MAPPER.valueToTree(read);
        assertThat(back.get("type").asString()).isEqualTo("hadoop-assess");
        assertThat(back.get("hdfs_connection_id").asString()).isEqualTo("nn");
        assertThat(back.has("hdfsConnectionId")).isFalse();
    }

    @Test
    @DisplayName("lot L05: an airflow job deserializes (dag_id), and the KNIME preferences of the contract ('key=value' list) too")
    void airflowAndKnimeRoundTrip() {
        Options airflow = MAPPER.readValue("{\"type\":\"airflow\",\"dag_id\":\"conso\",\"instance_type\":\"t\"}", Options.class);
        assertThat(airflow).isInstanceOfSatisfying(AirflowOptions.class, a -> assertThat(a.getDagId()).isEqualTo("conso"));
        assertThat(MAPPER.valueToTree(airflow).get("dag_id").asString()).isEqualTo("conso");

        Options knime = MAPPER.readValue("{\"type\":\"knime\",\"preferences\":[\"/instance/a/b=1\",\"c=x=y\"]}", Options.class);
        assertThat(knime).isInstanceOfSatisfying(KnimeOptions.class, k -> assertThat(k.getPreferences())
                .containsEntry("/instance/a/b", "1").containsEntry("c", "x=y"));
        JsonNode back = MAPPER.valueToTree(knime).get("preferences");
        assertThat(back.isArray()).isTrue();
        assertThat(back.get(0).asString()).isEqualTo("/instance/a/b=1");
        Options asObject = MAPPER.readValue("{\"type\":\"knime\",\"preferences\":{\"k\":\"v\"}}", Options.class);
        assertThat(((KnimeOptions) asObject).getPreferences()).containsEntry("k", "v");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> MAPPER.readValue("{\"type\":\"knime\",\"preferences\":[\"without-equals\"]}", Options.class))
                .hasMessageContaining("key=value");
    }

    @Test
    @DisplayName("init_steps of a docker job: read and rewritten under its contract name (2026-10-26)")
    void dockerInitStepsRoundTrip() {
        Options docker = MAPPER.readValue("{\"type\":\"docker\",\"image\":\"i\",\"init_steps\":"
                + "[{\"name\":\"a\",\"image\":\"registry.example.com/x:1\",\"command\":\"echo a\",\"run_as_user\":1000}]}", Options.class);
        assertThat(docker).isInstanceOfSatisfying(DockerOptions.class, d -> {
            assertThat(d.getInitSteps()).hasSize(1);
            assertThat(d.getInitSteps().get(0).getName()).isEqualTo("a");
            assertThat(d.getInitSteps().get(0).getCommand()).isEqualTo("echo a");
            assertThat(d.getInitSteps().get(0).getRunAsUser()).isEqualTo(1000L);
        });
        JsonNode back = MAPPER.valueToTree(docker);
        assertThat(back.has("initSteps")).isFalse();
        assertThat(back.get("init_steps").get(0).get("image").asString()).isEqualTo("registry.example.com/x:1");
        assertThat(back.get("init_steps").get(0).get("run_as_user").asLong()).isEqualTo(1000L);
    }

    /** The 20 types that the templates named by their FQCN, and the name that replaces them. */
    @Test
    @DisplayName("the names that the templates compare")
    void theNamesTheTemplatesCompare() {
        Map<Object, String> expected = new LinkedHashMap<>();
        expected.put(new AirflowOptions(), "airflow");
        expected.put(new graal.systems.system.HadoopAssessOptions(), "hadoop-assess");
        expected.put(new graal.systems.system.DltOptions(), "dlt");
        expected.put(new graal.systems.system.DbmateOptions(), "dbmate");
        expected.put(new graal.systems.system.HdfsCopyOptions(), "hdfs-copy");
        expected.put(new graal.systems.system.IcebergMigrationOptions(), "iceberg-migration");
        expected.put(new graal.systems.system.CompareOptions(), "compare");
        expected.put(new graal.systems.system.KafkaMirrorOptions(), "kafka-mirror");
        expected.put(new BashOptions(), "bash");
        expected.put(new DaskOptions(), "dask");
        expected.put(new DatabaseMigrationOptions(), "database-migration");
        expected.put(new DbtOptions(), "dbt");
        expected.put(new DockerOptions(), "docker");
        expected.put(new FlinkOptions(), "flink");
        expected.put(new HadoopOptions(), "hadoop");
        expected.put(new JupyterOptions(), "jupyter");
        expected.put(new KnimeOptions(), "knime");
        expected.put(new PythonOptions(), "python");
        expected.put(new RuntimeOptions(), "runtime");
        expected.put(new SASOptions(), "sas");
        expected.put(new SparkOptions(), "spark");
        expected.put(new ConditionTask(), "condition");
        expected.put(new EndTask(), "end");
        expected.put(new JobTask(), "job");
        expected.put(new ScriptTask(), "script");
        expected.put(new StartTask(), "start");
        expected.put(new WorkflowTask(), "workflow");
        expected.forEach((value, name) ->
                assertThat(JsonTypeNames.of(value)).as(value.getClass().getSimpleName()).isEqualTo(name));
    }

    /** A subclass elsewhere (another name, another package in time) keeps its ancestor's name. */
    @Test
    @DisplayName("a subclass inherits the name of its ancestor, as in Jackson")
    void aSubclassInheritsTheNameOfItsAncestor() {
        class SparkOptionsDeplacees extends SparkOptions {
        }
        assertThat(JsonTypeNames.of(new SparkOptionsDeplacees())).isEqualTo("spark");
    }

    @Test
    @DisplayName("a type without a name is an outright error, never a name deduced from the class")
    void aTypeWithoutANameIsRefused() {
        Options anonymous = new Options() {
        };
        assertThatThrownBy(() -> JsonTypeNames.of(anonymous))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No @JsonTypeName");
    }
}
