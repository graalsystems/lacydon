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
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.HashMap;

@Slf4j
@Service
public class OnDemandVolumeKubernetesJobEnricher implements JobEnricher {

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
            if (CommonFeatures.FEATURES_STORAGE_DISK.equals(featureStorage)) {
                options.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.options.claimName", "OnDemand");
                options.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.options.storageClass", "spark-default-managed");
                options.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.options.sizeLimit", "128Gi");
                options.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.mount.path", "/data");
                options.getConf().put("spark.kubernetes.executor.volumes.persistentVolumeClaim.spark-local-dir-tmp.mount.readOnly", "false");
            }
        }
        return Mono.just(job);
    }
}
