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

import graal.systems.system.*;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.JobEnricher;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.HashMap;

@Slf4j
@Service
public class EmptyVolumeKubernetesJobEnricher implements JobEnricher {

    @Override
    public boolean isSupported(Tenant tenant) {
        return true;
    }

    @Override
    public Mono<Job> verifyAndPrepareForJob(Tenant tenant, Job job) {
        if (job.getOptions() instanceof SparkOptions options) {
            if (options.getConf() == null) {
                options.setConf(new HashMap<>());
            }
            if (job.getMetadata() == null) {
                job.setMetadata(new Metadata());
            }

            String featureStorage = job.getMetadata().any().getOrDefault(CommonFeatures.FEATURES_STORAGE, CommonFeatures.FEATURES_STORAGE_DEFAULT).toString();
            if (CommonFeatures.FEATURES_STORAGE_EMPTY.equals(featureStorage)) {
                options.getConf().put("spark.kubernetes.driver.volumes.emptyDir.spark-local-dir-tmp.mount.path", "/opt/spark/work-dir");
                options.getConf().put("spark.kubernetes.driver.volumes.emptyDir.spark-local-dir-tmp.mount.readOnly", "false");
                options.getConf().put("spark.kubernetes.executor.volumes.emptyDir.spark-local-dir-tmp.mount.path", "/opt/spark/work-dir");
                options.getConf().put("spark.kubernetes.executor.volumes.emptyDir.spark-local-dir-tmp.mount.readOnly", "false");
            }
        }
        return Mono.just(job);
    }
}
