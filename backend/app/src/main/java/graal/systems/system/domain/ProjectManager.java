package graal.systems.system.domain;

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

import com.twelvemonkeys.image.ResampleOp;
import graal.systems.system.Project;
import graal.systems.system.RunStats;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.*;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.BufferedImageOp;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ProjectManager implements ProjectManagerInputPort {

    public static final long MAX_RESOLUTION = 2000 * 1000;
    public static final String BANNER_JPG = "banner.jpg";
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ProjectRepositoryAdapter projectRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    private final WorkflowSchedulerAdapter workflowSchedulerAdapter;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final ProjectBlobStorageAdapter projectBlobStorageAdapter;
    private final RbacService rbacService;
    private final ActivityRepositoryAdapter timelineRepositoryAdapter;
    /** Journaux et rapports conservés des runs des jobs du projet (lots L3 et L4). */
    private final graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;

    /** ADR 0114, lot K2 : les identités Kerberos du projet, retirées avec lui ; absent des tests qui le construisent à la main. */
    private graal.systems.system.adapter.KerberosIdentityRepositoryAdapter kerberosIdentities;

    @Autowired(required = false)
    void setKerberosIdentities(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter kerberosIdentities) {
        this.kerberosIdentities = kerberosIdentities;
    }

    /**
     * Les identités Kerberos d'un projet SUPPRIMÉ (ADR 0114, lot K2) : ses connexions (que la suppression du projet laisse en
     * base) cessent de les désigner, puis elles partent. Un échec est journalisé, jamais rendu : le projet est déjà parti.
     */
    private Mono<Void> purgeKerberosIdentities(Tenant tenant, Project project) {
        if (this.kerberosIdentities == null) {
            return Mono.empty();
        }
        return this.kerberosIdentities.purgeProject(tenant.getId(), project.getId())
                .doOnNext(n -> {
                    if (n > 0) {
                        log.info("Projet {} : {} identité(s) Kerberos retirée(s)", project.getId(), n);
                    }
                })
                .onErrorResume(e -> {
                    log.error("Projet {} : identités Kerberos non retirées, elles restent en base", project.getId(), e);
                    return Mono.empty();
                })
                .then();
    }

    @Override
    public Mono<Void> updateBanner(Tenant tenant, Project project, Flux<Blob> flux) {
        return this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT,
                internalUpdateBanner(tenant, project, flux)
        );
    }

    private Mono<Void> internalUpdateBanner(Tenant tenant, Project project, Flux<Blob> flux) {
        return this.projectBlobStorageAdapter.uploadBanner(tenant, project, prepareBlob(flux))
                .then();
    }

    @Override
    public Mono<Void> prepareProjects(Tenant tenant) {
        return this.projectBlobStorageAdapter.prepareProjects(tenant)
                .then();
    }

    protected static Mono<Blob> prepareBlob(Flux<Blob> flux) {
        Mono<InputStream> input = flux
                .flatMap(Blob::toDataBuffer)
                .reduce(DataBuffer::write)
                .map(DataBuffer::asInputStream);

        return input.map(bytes -> {
            try {
                DataBufferFactory factory = DefaultDataBufferFactory.sharedInstance;

                BufferedImage image = ImageIO.read(bytes);

                long width = image.getWidth();
                long height = image.getHeight();
                long resolution = width * height;

                // Reduce image size
                long newWidth = (long) ((width * Math.sqrt(MAX_RESOLUTION)) / Math.sqrt(resolution));
                long newHeight = (long) ((height * Math.sqrt(MAX_RESOLUTION)) / Math.sqrt(resolution));
                log.debug("Resizing to w{} * h{}", newWidth, newHeight);
                BufferedImageOp resampler = new ResampleOp((int) newWidth, (int) newHeight, ResampleOp.FILTER_LANCZOS);
                BufferedImage reducedImage = resampler.filter(image, null);

                // Change format
                ByteBufferBlob blob = new ByteBufferBlob();
                BlobMetadata metadata = new BlobMetadata();
                blob.setMetadata(metadata);
                metadata.setContentType(MediaType.IMAGE_JPEG);
                metadata.setFilename(BANNER_JPG);

                ByteArrayOutputStream out = new ByteArrayOutputStream();

                ImageWriter imageWriter = ImageIO.getImageWritersByFormatName("jpg").next();
                try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
                    imageWriter.setOutput(stream);
                    ImageWriteParam imageWriteParam = imageWriter.getDefaultWriteParam();
                    imageWriteParam.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    imageWriteParam.setCompressionQuality(0.9f);
                    imageWriter.write(null, new IIOImage(removeAlphaChannel(reducedImage), null, null), imageWriteParam);
                    metadata.setSize(stream.length());
                }

                Flux<DataBuffer> dataBufferFlux = DataBufferUtils.readInputStream(() -> {
                    return new ByteArrayInputStream(out.toByteArray());
                }, factory, 32 * 1024 * 1024);
                blob.setData(dataBufferFlux);

//                        // TODO generate other formats
//                        BufferedImageOp resampler = new ResampleOp(400, 0, ResampleOp.FILTER_LANCZOS); // A good default filter, see class documentation for more info
//                        BufferedImage output = resampler.filter(input, null);

                return blob;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static BufferedImage removeAlphaChannel(BufferedImage img) {
        if (!img.getColorModel().hasAlpha()) {
            return img;
        }

        BufferedImage target = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        // g.setColor(new Color(color, false));
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.drawImage(img, 0, 0, null);
        g.dispose();

        return target;
    }

    @Override
    public Mono<Blob> findBanner(Tenant tenant, Project project, String size) {
        return this.projectBlobStorageAdapter.downloadBanner(tenant, project, BANNER_JPG, size);
    }

    @Override
    public Mono<Project> updateProject(Tenant tenant, Project oldProject, Project newProject) {
        newProject.setUpdated(this.instantFactory.now());
        return this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, oldProject.getId(), CommonActions.PROJECT_EDIT,
                this.projectRepositoryAdapter.updateProject(tenant, newProject)
                        .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j))
                        .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .flatMap(a -> {
                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                        return this.timelineRepositoryAdapter.updateProject(tenant, authentication.getUser(), oldProject, newProject)
                                                .thenReturn(r);
                                    }
                                    return Mono.just(r);
                                })
                                .onErrorResume(e -> Mono.just(r)))
        );
    }

    @Override
    public Flux<Project> findProjects(Tenant tenant) {
        return this.projectRepositoryAdapter.findProjectsWithUserScope(tenant)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.PROJECT_READ));
    }

    @Override
    public Mono<Project> findProjectById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, id, CommonActions.PROJECT_READ,
                this.projectRepositoryAdapter.findProjectById(tenant, id)
        );
    }

    @Override
    public Mono<Project> findSystemProject(Tenant tenant) {
        return this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, tenant.getId() + "-system", CommonActions.PROJECT_ADMIN,
                this.projectRepositoryAdapter.findProjectWithSystemScope(tenant)
        );
    }

    @Override
    public Mono<Project> createProject(Tenant tenant, Project project) {
        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.PROJECT_CREATE,
                                        this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.PROJECTS_MAX, 1)
                                                .flatMap(b -> {
                                                    if (b.getT1()) {
                                                        Instant now = this.instantFactory.now();
                                                        project.setUpdated(now);
                                                        project.setCreated(now);
                                                        if (project.getMetadata() == null) {
                                                            project.setMetadata(new Metadata());
                                                        }
                                                        project.setFavorite(true);
                                                        // Facultative au contrat, NOT NULL en base : sans elle, 500 (2026-10-03).
                                                        if (project.getDescription() == null) {
                                                            project.setDescription("");
                                                        }
                                                        if (StringUtils.isBlank(project.getBadge())) {
                                                            // create a big random number - maximum is ffffff (hex) = 16777215 (dez)
                                                            int nextInt = new Random().nextInt(0xffffff + 1);
                                                            // format it as hexadecimal string (with hashtag and leading zeros)
                                                            String colorCode = String.format("#%06x", nextInt);

                                                            // Le format porte déjà le « # » : l'ancien `"#" + colorCode` écrivait « ##1a2b3c ».
                                                            project.setBadge(colorCode);
                                                        }
                                                        project.setId(UUID.randomUUID().toString());

                                                        InternalAuthentication authentication = (InternalAuthentication) a;
                                                        if (AuthenticationType.USER.equals(authentication.getType())) {
                                                            project.setOwner(authentication.getUser().getId());
                                                        } else if (AuthenticationType.CLIENT.equals(authentication.getType()) && StringUtils.isBlank(project.getOwner())) {
                                                            return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
                                                        }

                                                        return this.projectRepositoryAdapter.createProject(tenant, project)
                                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.PROJECTS_MAX, 1).thenReturn(p))
                                                                .flatMap(r -> Mono.defer(() -> {
                                                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                                return this.timelineRepositoryAdapter.follow(tenant, authentication.getUser(), project)
                                                                                        .then(this.timelineRepositoryAdapter.createProject(tenant, authentication.getUser(), project))
                                                                                        .thenReturn(r);
                                                                            }
                                                                            return Mono.just(r);
                                                                        })
                                                                        .onErrorResume(e -> Mono.just(r)))
                                                                ;
                                                    }
                                                    return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("projects", b.getT2(), b.getT3(), b.getT4()));
                                                })
                                                .flatMap(p -> {
                                                    // Assign to a real user, or assign from a client app and use owner
                                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                                        log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                        return this.rbacService.assignForCurrentUser(tenant, CommonRoles.PROJECT_OWNER, CommonActions.PROJECT, p.getId()).thenReturn(p);
                                                    }
                                                    log.debug("Assign for owner {}", project.getOwner());
                                                    return this.rbacService.assign(
                                                            tenant,
                                                            CommonRoles.PROJECT_OWNER,
                                                            authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                            project.getOwner(),
                                                            CommonActions.PROJECT,
                                                            p.getId()
                                                    ).thenReturn(p);
                                                })
                                )
                        );
    }

    @Override
    public Mono<Project> deleteProjectById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, id, CommonActions.PROJECT_DELETE,
                this.findProjectById(tenant, id)
                        .flatMap(project -> {
                            if (project.isLocked()) {
                                return Mono.error(StandardErrorCodes.PROJECT_LOCKED.wrapAsException(id));
                            }
                            // Dette 17 : les affectations des jobs du projet, puis du projet, partent avec eux —
                            // APRÈS les suppressions. Rien n'est transactionnel ici : oubliées avant, une
                            // suppression qui échoue laissait un projet vivant sans Owner (seul /* le voyait).
                            // Les ids des jobs sont lus d'abord : ils n'existent plus ensuite.
                            return this.jobRepositoryAdapter.findJobIdsForProject(tenant, project).collectList()
                                    // Où les runs du projet ont tourné : le ménage ne vise que ces cibles, chacune bornée
                                    // (une cible muette tenait la suppression plus de 15 min, 2026-11-25).
                                    .flatMap(jobIds -> this.jobRepositoryAdapter.findRunTargetsByProject(tenant, project).collectList()
                                    .flatMap(runs -> this.jobSchedulerAdapter.cleanForProject(tenant, project, runs))
                                    .then(this.workflowSchedulerAdapter.cleanForProject(tenant, project))
                                    .then(this.jobRepositoryAdapter.deleteRunForProject(tenant, project))
                                    .then(this.jobRepositoryAdapter.deleteJobForProject(tenant, project))
                                    .then(this.projectRepositoryAdapter.deleteProject(tenant, project))
                                    .then(Mono.defer(() -> purgeKerberosIdentities(tenant, project)))
                                    .then(Mono.defer(() -> this.runRetentionManagerInputPort.forgetJobs(tenant, jobIds)))
                                    .thenMany(Flux.fromIterable(jobIds))
                                    .concatMap(jobId -> this.rbacService.forgetResource(tenant, CommonActions.JOB, jobId))
                                    .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.PROJECT, project.getId()))))
                                    .then(this.searchOperationAdapter.delete(tenant, project))
                                    .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.PROJECTS_MAX, -1)
                                            .thenReturn(project))
                                    .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                            .map(SecurityContext::getAuthentication)
                                            .flatMap(a -> {
                                                InternalAuthentication authentication = (InternalAuthentication) a;
                                                if (AuthenticationType.USER.equals(authentication.getType())) {
                                                    return this.timelineRepositoryAdapter.deleteProject(tenant, authentication.getUser(), project)
                                                            .thenReturn(r);
                                                }
                                                return Mono.just(r);
                                            })
                                            .onErrorResume(e -> Mono.just(r)))
                                    ;
                        })
        );
    }

    @Override
    public Mono<RunStats> getStatsByProject(Tenant tenant, Project project) {
        return this.jobRepositoryAdapter.getStatsByProject(tenant, project);
    }
}
