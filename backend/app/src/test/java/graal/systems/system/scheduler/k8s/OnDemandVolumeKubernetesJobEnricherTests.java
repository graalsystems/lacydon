package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.CommonFeatures;
import graal.systems.system.Job;
import graal.systems.core.Metadata;
import graal.systems.system.SparkOptions;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.Map;

public class OnDemandVolumeKubernetesJobEnricherTests {

    private OnDemandVolumeKubernetesJobEnricher onDemandVolumeKubernetesJobEnricher = new OnDemandVolumeKubernetesJobEnricher();

    @Test
    public void defaultOptions() {

        // Given
        Job job = new Job();
        job.setOptions(new SparkOptions());

        // When
        Mono<Job> mono = this.onDemandVolumeKubernetesJobEnricher.verifyAndPrepareForJob(null, job);

        // Then
        Job expectedJob = new Job();
        expectedJob.setMetadata(new Metadata());
        SparkOptions expectedOptions = new SparkOptions();
        Map<String, String> expectedConf = new HashMap<>();
        expectedOptions.setConf(expectedConf);
        expectedJob.setOptions(expectedOptions);

        StepVerifier
                .create(mono)
                .expectNext(expectedJob)
                .expectComplete()
                .verify();
    }

    @Test
    public void other() {

        // Given
        Job job = new Job();
        job.setOptions(new SparkOptions());
        Metadata metadata = new Metadata();
        metadata.set(CommonFeatures.FEATURES_STORAGE, CommonFeatures.FEATURES_STORAGE_EMPTY);
        job.setMetadata(metadata);

        // When
        Mono<Job> mono = this.onDemandVolumeKubernetesJobEnricher.verifyAndPrepareForJob(null, job);

        // Then
        Job expectedJob = new Job();
        expectedJob.setMetadata(metadata);
        SparkOptions expectedOptions = new SparkOptions();
        Map<String, String> expectedConf = new HashMap<>();
        expectedOptions.setConf(expectedConf);
        expectedJob.setOptions(expectedOptions);

        StepVerifier
                .create(mono)
                .expectNext(expectedJob)
                .expectComplete()
                .verify();
    }

    @Test
    public void customOptions() {

        // Given
        Job job = new Job();
        job.setOptions(new SparkOptions());
        Metadata metadata = new Metadata();
        metadata.set(CommonFeatures.FEATURES_STORAGE, CommonFeatures.FEATURES_STORAGE_DISK);
        job.setMetadata(metadata);

        // When
        Mono<Job> mono = this.onDemandVolumeKubernetesJobEnricher.verifyAndPrepareForJob(null, job);

        // Then
        Job expectedJob = new Job();
        expectedJob.setMetadata(metadata);
        SparkOptions expectedOptions = new SparkOptions();
        HashMap<String, String> expectedConf = new HashMap<>();
        expectedOptions.setConf(expectedConf);
        expectedOptions.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.options.claimName", "OnDemand");
        expectedOptions.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.options.storageClass", "spark-default-managed");
        expectedOptions.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.options.sizeLimit", "128Gi");
        expectedOptions.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.mount.path", "/data");
        expectedOptions.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.mount.readOnly", "false");
        expectedJob.setOptions(expectedOptions);

        StepVerifier
                .create(mono)
                .expectNext(expectedJob)
                .expectComplete()
                .verify();
    }
}
