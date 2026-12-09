package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.JvmOptions;
import graal.systems.system.SqoopOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link HadoopS3Access} : quels buckets un run Hadoop ou Sqoop nomme, et la configuration S3A qu'il reçoit. */
class HadoopS3AccessTest {

    private static Job job(String type, List<String> parameters) {
        Job job = TemplateModels.job(TemplateModels.options(type));
        job.setParameters(parameters);
        return job;
    }

    @Test
    @DisplayName("les types concernés : apachehadoop, apachemapreduce, apachesqoop — pas hive (Iceberg, signature déportée), ni hadoop (YARN)")
    void appliesToHadoopAndSqoopOnly() {
        assertThat(HadoopS3Access.applies(TemplateModels.options("apachehadoop"))).isTrue();
        assertThat(HadoopS3Access.applies(TemplateModels.options("apachemapreduce"))).isTrue();
        assertThat(HadoopS3Access.applies(TemplateModels.options("apachesqoop"))).isTrue();
        assertThat(HadoopS3Access.applies(TemplateModels.options("hive"))).isFalse();
        assertThat(HadoopS3Access.applies(TemplateModels.options("hadoop"))).isFalse();
        assertThat(HadoopS3Access.applies(TemplateModels.options("spring-batch"))).isFalse();
    }

    @Test
    @DisplayName("paramètres du job, du run et valeurs des propriétés : chaque s3a://<bucket>, une fois")
    void bucketsFromParametersRunAndProperties() {
        Job job = job("apachemapreduce", List.of("grep", "s3a://energie-demo/raw/eco2mix-brut/x.csv", "s3a://energie-demo/hadoop/out", "^[0-9]+;"));
        ((JvmOptions) job.getOptions()).setProperties(new TreeMap<>(Map.of("mapreduce.output.fileoutputformat.outputdir", "s3a://autre/sortie")));
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of("--extra=s3a://troisieme.bucket"));

        assertThat(HadoopS3Access.buckets(job, run)).containsExactly("autre", "energie-demo", "troisieme.bucket");
        assertThat(HadoopS3Access.buckets(job("apachehadoop", List.of("pi", "2", "20")), null)).isEmpty();
        assertThat(HadoopS3Access.buckets(job("apachehadoop", List.of("s3://pas-s3a/x", "hdfs://nn/x")), null))
                .as("seul s3a:// est S3A dans Hadoop 3.4").isEmpty();
    }

    @Test
    @DisplayName("sqoop : la ligne de commande compte (--target-dir, --warehouse-dir)")
    void sqoopCommand() {
        Job job = job("apachesqoop", List.of());
        ((SqoopOptions) job.getOptions()).setCommand("import --connect jdbc:x --table t --warehouse-dir 's3a://energie-demo/sqoop' -m 1");
        assertThat(HadoopS3Access.buckets(job, null)).containsExactly("energie-demo");
    }

    @Test
    @DisplayName("un nom qui n'est pas un nom de bucket S3 : 400 LOWCODE_S3_BUCKET, pas un run sans clés")
    void invalidBucketName() {
        for (String bad : List.of("s3a://Majuscules/x", "s3a://$(graal_pwned)/x", "s3a://a/x", "s3a:///x", "s3a://cle:secret@b/x")) {
            assertThatThrownBy(() -> HadoopS3Access.buckets(job("apachemapreduce", List.of(bad)), null))
                    .as(bad).isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET");
        }
    }

    @Test
    @DisplayName("la configuration S3A : endpoint, région, style de chemin, fournisseur de l'environnement — aucun identifiant")
    void propertiesCarryNoCredential() {
        Map<String, String> p = HadoopS3Access.properties(
                new LowCodeS3Credentials.Resolved("ACCESS-MARKER", "SECRET-MARKER", "https://s3.dev.graal.example", null, null));

        assertThat(p).containsEntry("fs.s3a.endpoint", "https://s3.dev.graal.example")
                .containsEntry("fs.s3a.connection.ssl.enabled", "true")
                .containsEntry("fs.s3a.endpoint.region", "us-east-1")
                .containsEntry("fs.s3a.path.style.access", "true")
                .containsEntry("fs.s3a.aws.credentials.provider", HadoopS3Access.ENV_CREDENTIALS_PROVIDER)
                .doesNotContainKeys("fs.s3a.access.key", "fs.s3a.secret.key");
        assertThat(p.values()).noneMatch(v -> v.contains("MARKER"));

        Map<String, String> aws = HadoopS3Access.properties(
                new LowCodeS3Credentials.Resolved("a", "s", "", "eu-west-3", false));
        assertThat(aws).doesNotContainKey("fs.s3a.endpoint").containsEntry("fs.s3a.endpoint.region", "eu-west-3")
                .containsEntry("fs.s3a.path.style.access", "false");
    }

    @Test
    @DisplayName("endpoint ou région qu'un core-site.xml ou un shell interpréterait : 400")
    void invalidEndpointOrRegion() {
        for (String endpoint : List.of("http://rgw\"><x>", "http://user:pass@rgw", "ftp://rgw", "http://rgw/a b", "http://rgw/$(x)")) {
            assertThatThrownBy(() -> HadoopS3Access.properties(new LowCodeS3Credentials.Resolved("a", "s", endpoint, null, null)))
                    .as(endpoint).isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET");
        }
        assertThatThrownBy(() -> HadoopS3Access.properties(new LowCodeS3Credentials.Resolved("a", "s", "http://rgw:7480", "eu<x>", null)))
                .isInstanceOf(InternalException.class);
        assertThat(HadoopS3Access.properties(new LowCodeS3Credentials.Resolved("a", "s", "http://10.0.40.10:7480", null, null)))
                .containsEntry("fs.s3a.connection.ssl.enabled", "false");
    }
}
