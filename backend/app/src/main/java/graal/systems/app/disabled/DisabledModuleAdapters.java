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
 * Les ports d'un module <strong>coupe par son drapeau</strong> : 501 {@code feature_disabled},
 * et l'application demarre quand meme.
 *
 * <h2>Le probleme que cela resout (C7, 2026-09-28)</h2>
 * <p>Regle 2 de {@code CLAUDE.md} : un drapeau {@code graal.<service>.<module>.enabled=false}
 * coupe le module, et ses operations repondent 501, jamais 404. Pour un adaptateur dont le
 * domaine a besoin, couper le module retirait le bean : soit le contexte ne demarrait plus (port
 * injecte seul, comme {@link ProjectBlobStorageAdapter}), soit le domaine repondait
 * {@code TENANT_CONFIGURATION_ERROR} (ports injectes en liste). Mesure par
 * {@code FeatureFlagsContractTest}, ligne par ligne dans {@code flags/drapeaux.tsv}.</p>
 *
 * <h2>Pourquoi conditionne au drapeau, et pas {@code @ConditionalOnMissingBean}</h2>
 * <p>{@code DisabledAdapters} utilise {@code @ConditionalOnMissingBean} pour des ports qui n'ont
 * AUCUN adaptateur reel. Ici, l'adaptateur reel existe et arrive par un {@code @Import} du
 * {@code *Module} : or une configuration de l'application (balayee depuis
 * {@code graal.systems.app}) est chargee AVANT les classes importees par les modules, et la
 * condition ne verrait pas encore l'adaptateur reel — les deux beans coexisteraient. La condition
 * sur le drapeau lui-meme est deterministe : le bouchon existe si et seulement si le module est
 * coupe. Chaque {@code havingValue = "false"} ci-dessous reprend EXACTEMENT le drapeau du
 * {@code *Module} correspondant.</p>
 *
 * <h2>Ce qui repond 501, ce qui ne fait rien</h2>
 * <p>Les operations d'un utilisateur (deposer, lire, lister, telecharger, supprimer un fichier,
 * creer un modele) levent {@link FeatureDisabledException}. Les gestes d'intendance que le domaine
 * fait de lui-meme rendent {@code Mono.empty()} : preparer le stockage d'un locataire, et nettoyer
 * le stockage apres la suppression d'une ligne en base — il n'y a rien a preparer ni a nettoyer
 * dans un stockage coupe, et lever la ferait echouer une suppression deja faite (meme raisonnement
 * que {@code EndpointSchedulerAdapter.delete} dans {@code DisabledAdapters}). {@code isSupported}
 * rend {@code true} : c'est ce bouchon qui repond pour le locataire, sinon le domaine repondrait
 * « configuration du locataire en erreur », ce qui est faux.</p>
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
     * {@link PublicIpServiceManager} est une classe, pas un port : le bouchon en est une sous-classe.
     * Ses trois methodes publiques levent — la liste des plages d'IP des fournisseurs cloud n'est
     * pas « vide » quand le module est coupe, elle est inconnue. {@code init()} ne construit pas de
     * client HTTP : ce bouchon n'appelle personne.
     */
    @Bean
    @RuntimeFlagFallback("graal.shared.public-ips.enabled")
    public PublicIpServiceManager disabledPublicIpServiceManager() {
        String feature = "shared.public-ips";
        return new PublicIpServiceManager() {

            @Override
            public void init() {
                // rien : aucun appel sortant quand le module est coupe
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
    // --- notification/extensions/simple-mail-provider et teams-webhook-provider ----------------

    /**
     * Un canal de message coupe. {@link MessageChannelAdapter} est un port a PROTOCOLE : le domaine
     * prend le premier adaptateur qui repond {@code isSupported(protocole)}. Un bouchon generique
     * ({@link DisabledModulePorts}) n'existerait pas (l'autre canal fournit encore le port), et le
     * domaine repondrait « protocole inconnu » (500 {@code UNKNOWN}) a un {@code mail:} ou un
     * {@code teams:} — faux : le protocole est connu, sa fonction est coupee. Le bouchon ne
     * reconnait donc QUE son protocole, et repond 501.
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
