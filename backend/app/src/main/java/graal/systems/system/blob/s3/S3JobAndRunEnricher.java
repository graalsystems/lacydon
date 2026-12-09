//package graal.systems.system.blob.s3;
//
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
//
//import graal.systems.system.*;
//import graal.systems.system.adapter.JobEnricher;
//import graal.systems.system.adapter.RunEnricher;
//import graal.systems.system.port.InfrastructureManagerInputPort;
//import graal.systems.core.Tenant;
//import lombok.RequiredArgsConstructor;
//import lombok.extern.slf4j.Slf4j;
//import org.springframework.beans.factory.annotation.Autowired;
//import org.springframework.stereotype.Service;
//import reactor.core.publisher.Mono;
//import reactor.core.scheduler.Schedulers;
//import reactor.util.function.Tuple2;
//import reactor.util.function.Tuples;
//
//import java.util.HashMap;
//
//@Slf4j
//@Service
//@RequiredArgsConstructor(onConstructor = @__(@Autowired))
//public class S3JobAndRunEnricher implements JobEnricher, RunEnricher {
//
//    public static final String SPARK_LOG = "spark/log";
//    private final S3BlobStorageClient s3BlobStorageClient;
//    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
//
//    @Override
//    public boolean isSupported(Tenant tenant) {
//        return true;
//    }
//
//    @Override
//    public boolean isSupported(Tenant tenant, Infrastructure infrastructure) {
//        return infrastructure.getTarget() instanceof KubernetesTarget &&
//                infrastructure.getMetadata().any().get("spark-blob-storage-type") != null &&
//                infrastructure.getMetadata().any().get("spark-blob-storage-type").toString().equals("s3");
//    }
//
//    @Override
//    public Mono<Job> verifyAndPrepareForJob(Tenant tenant, Job job) {
//        return Mono.just(job);
//    }
//
//    @Override
//    public Mono<Tuple2<Job, JobRun>> verifyAndPrepareForRun(Tenant tenant, Job job, JobRun run) {
//        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, run.getInfrastructureId())
//                .flatMap(infrastructure -> {
//                    if (job.getOptions() instanceof SparkOptions) {
//                        String bucket = infrastructure.getMetadata().any().get("spark-blob-storage-bucket").toString();
//                        log.debug("Prepare access to S3 bucket for Spark {}", bucket);
//                        return this.s3BlobStorageClient.ensureFolder(infrastructure.getMetadata(), "spark", bucket, SPARK_LOG)
//                                .then(
//                                        Mono.fromCallable(() -> {
//                                            String accessKeyId = infrastructure.getMetadata().any().get("spark-blob-storage-access-id").toString();
//                                            String accessKeySecret = infrastructure.getMetadata().any().get("spark-blob-storage-access-secret").toString();
//
//                                            if (job.getOptions() instanceof SparkOptions options) {
//                                                prepareSpark(infrastructure, bucket, accessKeyId, accessKeySecret, options);
//                                            }
//                                            return Tuples.of(job, run);
//                                        }).subscribeOn(Schedulers.boundedElastic()));
//                    }
//                    return Mono.just(Tuples.of(job, run));
//                }).subscribeOn(Schedulers.boundedElastic());
//    }
//
//    protected void prepareSpark(Infrastructure infrastructure, String bucket, String accessKeyId, String accessKeySecret, SparkOptions options) {
//        // String region = infrastructure.getMetadata().any().get("datalake-blob-storage-region").toString();
//        String endpoint = infrastructure.getMetadata().any().getOrDefault("spark-blob-storage-endpoint-internal",
//                        infrastructure.getMetadata().any().getOrDefault("spark-blob-storage-endpoint", "").toString())
//                .toString();
//        Boolean pathStyleAccess = Boolean.valueOf(infrastructure.getMetadata().any().getOrDefault("spark-blob-storage-path-style-access", "false").toString());
//        Boolean ssl = Boolean.valueOf(infrastructure.getMetadata().any().getOrDefault("spark-blob-storage-ssl", "true").toString());
//
//        if (options.getConf() == null) {
//            options.setConf(new HashMap<>());
//        }
//        options.getConf().put("spark.eventLog.dir", "s3://" + bucket + "/" + SPARK_LOG);
//
//        options.getConf().put("spark.hadoop.fs.s3a.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem");
//        options.getConf().put("spark.hadoop.fs.s3.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem");
//        options.getConf().put("spark.hadoop.fs.s3n.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem");
//
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".aws.credentials.provider", "org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider");
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".endpoint", endpoint);
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".path.style.access", pathStyleAccess.toString());
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".connection.ssl.enabled", ssl.toString());
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".connection.maximum", "15");
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".attempts.maximum", "20");
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".connection.establish.timeout", "5000");
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".connection.timeout", "5000");
//
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".fs.s3a.access.key", accessKeyId);
//        options.getConf().put("spark.hadoop.fs.s3a.bucket." + bucket + ".fs.s3a.secret.key", accessKeySecret);
//    }
//}
