package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.network.PublicIpServiceManager;
import graal.systems.notification.Message;
import graal.systems.notification.adapter.MessageChannelAdapter;
import graal.systems.network.ServiceProviderIpRange;
import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.system.Model;
import graal.systems.system.Project;
import graal.systems.system.adapter.BucketStorageAdapter;
import graal.systems.system.adapter.DataStorageAdapter;
import graal.systems.system.adapter.LibraryBlobStorageAdapter;
import graal.systems.system.adapter.ModelBlobStorageAdapter;
import graal.systems.system.adapter.ProjectBlobStorageAdapter;
import graal.systems.app.modules.RuntimeFlagFallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

/**
 * The ports of a module <strong>switched off by its flag</strong>: 501 {@code feature_disabled},
 * and the application starts anyway.
 *
 * <h2>The problem this solves (C7, 2026-09-28)</h2>
 * <p>Rule 2 of {@code CLAUDE.md}: a flag {@code graal.<service>.<module>.enabled=false}
 * switches the module off, and its operations answer 501, never 404. For an adapter that the
 * domain needs, switching the module off removed the bean: either the context no longer started (port
 * injected alone, like {@link ProjectBlobStorageAdapter}), or the domain answered
 * {@code TENANT_CONFIGURATION_ERROR} (ports injected as a list). Measured by
 * {@code FeatureFlagsContractTest}, line by line in {@code flags/flags.tsv}.</p>
 *
 * <h2>Why conditional on the flag, and not {@code @ConditionalOnMissingBean}</h2>
 * <p>{@code DisabledAdapters} uses {@code @ConditionalOnMissingBean} for ports that have
 * NO real adapter. Here, the real adapter exists and arrives through an {@code @Import} of the
 * {@code *Module}: now an application configuration (scanned from
 * {@code graal.systems.app}) is loaded BEFORE the classes imported by the modules, and the
 * condition would not yet see the real adapter — both beans would coexist. The condition
 * on the flag itself is deterministic: the stub exists if and only if the module is
 * switched off. Each {@code havingValue = "false"} below takes up EXACTLY the flag of the
 * corresponding {@code *Module}.</p>
 *
 * <h2>What answers 501, what does nothing</h2>
 * <p>A user's operations (upload, read, list, download, delete a file,
 * create a template) throw {@link FeatureDisabledException}. The housekeeping actions that the domain
 * performs on its own return {@code Mono.empty()}: preparing a tenant's storage, and cleaning
 * up storage after a row is deleted from the database — there is nothing to prepare or clean
 * in switched-off storage, and throwing would make a deletion already done fail (same reasoning
 * as {@code EndpointSchedulerAdapter.delete} in {@code DisabledAdapters}). {@code isSupported}
 * returns {@code true}: it is this stub that answers for the tenant, otherwise the domain would answer
 * "tenant configuration in error", which is false.</p>
 */
@Configuration(proxyBeanMethods = false)
public class DisabledModuleAdapters {

    // --- system/extensions/s3-data-blob-storage ------------------------------------------------

    @Bean
    @RuntimeFlagFallback("graal.system.s3-data-blob-storage.enabled")
    public DataStorageAdapter disabledDataStorageAdapter() {
        String feature = "system.s3-data-blob-storage";
        return new DataStorageAdapter() {

            @Override
            public boolean isSupported(Tenant tenant) {
                return true;
            }

            @Override
            public Mono<Void> uploadFile(Tenant tenant, String path, Flux<Blob> data) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Blob> downloadFile(Tenant tenant, String id) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Void> prepareDatalake(Tenant tenant) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> ensureFolder(Tenant tenant, String folder) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Flux<File> getChildren(Tenant tenant, String path) {
                return Flux.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Void> deleteFiles(Tenant tenant, List<String> paths) {
                return Mono.error(new FeatureDisabledException(feature));
            }
        };
    }

    @Bean
    @RuntimeFlagFallback("graal.system.s3-data-blob-storage.enabled")
    public BucketStorageAdapter disabledBucketStorageAdapter() {
        String feature = "system.s3-data-blob-storage";
        return new BucketStorageAdapter() {

            @Override
            public boolean isSupported(Tenant tenant, Bucket bucket) {
                return true;
            }

            @Override
            public Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String id) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Flux<File> getChildren(Tenant tenant, Bucket bucket, String path) {
                return Flux.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths) {
                return Mono.error(new FeatureDisabledException(feature));
            }
        };
    }

    // --- system/extensions/s3-library-blob-storage ---------------------------------------------

    @Bean
    @RuntimeFlagFallback("graal.system.s3-library-blob-storage.enabled")
    public LibraryBlobStorageAdapter disabledLibraryBlobStorageAdapter() {
        String feature = "system.s3-library-blob-storage";
        return new LibraryBlobStorageAdapter() {

            @Override
            public Flux<BlobMetadata> uploadLibrary(Tenant tenant, Flux<Blob> data) {
                return Flux.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Blob> downloadBlob(Tenant tenant, String id) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public boolean isSupported(Tenant tenant) {
                return true;
            }

            @Override
            public Mono<Void> prepareLibraries(Tenant tenant) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> deleteLibraryById(Tenant tenant, String id) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Flux<BlobMetadata> findAllMetadata(Tenant tenant) {
                return Flux.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Flux<BlobMetadata> findMetadataForIds(Tenant tenant, List<String> ids) {
                return Flux.error(new FeatureDisabledException(feature));
            }
        };
    }

    // --- system/extensions/s3-model-blob-storage -----------------------------------------------

    @Bean
    @RuntimeFlagFallback("graal.system.s3-model-blob-storage.enabled")
    public ModelBlobStorageAdapter disabledModelBlobStorageAdapter() {
        String feature = "system.s3-model-blob-storage";
        return new ModelBlobStorageAdapter() {

            @Override
            public Flux<BlobMetadata> uploadModel(Tenant tenant, Model model, String versionId, Flux<Blob> data) {
                return Flux.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Blob> downloadBlob(Tenant tenant, String id, String versionId) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public boolean isSupported(Tenant tenant) {
                return true;
            }

            @Override
            public Mono<Void> prepareModels(Tenant tenant) {
                return Mono.empty();
            }

            @Override
            public Mono<BlobMetadata> findMetadataForId(Tenant tenant, String s, String id) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Void> createModel(Tenant tenant, Model model) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Void> deleteModelById(Tenant tenant, Model model) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> deleteVersionByModelId(Tenant tenant, Model model, String versionId) {
                return Mono.empty();
            }
        };
    }

    // --- system/extensions/s3-project-blob-storage ---------------------------------------------

    @Bean
    @RuntimeFlagFallback("graal.system.s3-project-blob-storage.enabled")
    public ProjectBlobStorageAdapter disabledProjectBlobStorageAdapter() {
        String feature = "system.s3-project-blob-storage";
        return new ProjectBlobStorageAdapter() {

            @Override
            public Mono<BlobMetadata> uploadBanner(Tenant tenant, Project project, Mono<Blob> data) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<Blob> downloadBanner(Tenant tenant, Project project, String name, String size) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public boolean isSupported(Tenant tenant) {
                return true;
            }

            @Override
            public Mono<Void> deleteBanners(Tenant tenant, String id) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> prepareProjects(Tenant tenant) {
                return Mono.empty();
            }
        };
    }

    // --- shared/public-ips ---------------------------------------------------------------------

    /**
     * {@link PublicIpServiceManager} is a class, not a port: the stub is a subclass of it.
     * Its three public methods throw — the list of cloud providers' IP ranges is not
     * "empty" when the module is switched off, it is unknown. {@code init()} does not build an
     * HTTP client: this stub calls no one.
     */
    @Bean
    @RuntimeFlagFallback("graal.shared.public-ips.enabled")
    public PublicIpServiceManager disabledPublicIpServiceManager() {
        String feature = "shared.public-ips";
        return new PublicIpServiceManager() {

            @Override
            public void init() {
                // nothing: no outbound call when the module is switched off
            }

            @Override
            public Mono<List<ServiceProviderIpRange>> findPublicIpsForService(String service) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<List<ServiceProviderIpRange>> findAnyPublicIpsForServiceAndRegion(String service, String region) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public Mono<List<ServiceProviderIpRange>> findPublicIpsForServiceAndRegion(String service, String region, boolean withAny) {
                return Mono.error(new FeatureDisabledException(feature));
            }
        };
    }
    // --- notification/extensions/simple-mail-provider and teams-webhook-provider ----------------

    /**
     * A switched-off message channel. {@link MessageChannelAdapter} is a PROTOCOL port: the domain
     * takes the first adapter that answers {@code isSupported(protocol)}. A generic stub
     * ({@link DisabledModulePorts}) would not exist (the other channel still provides the port), and the
     * domain would answer "unknown protocol" (500 {@code UNKNOWN}) to a {@code mail:} or a
     * {@code teams:} — false: the protocol is known, its feature is switched off. The stub therefore
     * recognizes ONLY its protocol, and answers 501.
     */
    static MessageChannelAdapter disabledChannel(String protocol, String feature) {
        return new MessageChannelAdapter() {

            @Override
            public boolean isSupported(String candidate) {
                return protocol.equals(candidate);
            }

            @Override
            public Mono<Message> sendMessage(Message message, Optional<Blob> attachment) {
                return Mono.error(new FeatureDisabledException(feature));
            }

            @Override
            public String toString() {
                return "501 feature_disabled " + feature + " (canal " + protocol + ")";
            }
        };
    }

    @Bean
    @RuntimeFlagFallback("graal.notification.simple-mail-provider.enabled")
    public MessageChannelAdapter disabledMailMessageChannelAdapter() {
        return disabledChannel("mail", "notification.simple-mail-provider");
    }

    @Bean
    @RuntimeFlagFallback("graal.notification.teams-webhook-provider.enabled")
    public MessageChannelAdapter disabledTeamsMessageChannelAdapter() {
        return disabledChannel("teams", "notification.teams-webhook-provider");
    }
}
