package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Model;
import graal.systems.system.ModelVersion;
import graal.systems.system.Project;
import graal.systems.system.adapter.ModelRegistryAdapter;
import graal.systems.system.port.ProjectManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.data.domain.PageRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Les règles du registre de modèles (ADR 0042) : droits du projet, identifiant, nom, étape, source. */
class ModelManagerTest {

    private final Tenant tenant = new Tenant();
    private final Set<String> granted = new HashSet<>();
    private ModelRegistryAdapter registry;
    private ProjectManagerInputPort projects;
    private ModelManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-a");
        this.registry = Mockito.mock(ModelRegistryAdapter.class);
        this.projects = Mockito.mock(ProjectManagerInputPort.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.hasPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Scope.class)))
                .thenAnswer(inv -> Mono.just(allowed(inv.getArgument(1))));
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Scope.class), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> allowed(inv.getArgument(1)) ? inv.getArgument(2) : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("refusé")));
        this.manager = new ModelManager(this.registry, rbac, this.projects);
    }

    private boolean allowed(Scope scope) {
        return this.granted.contains(scope.getId() + ":" + scope.getPermission());
    }

    private static Model model(String project, String name) {
        Model model = new Model();
        model.setProjectId(project);
        model.setName(name);
        model.setId(project + "." + name);
        return model;
    }

    @Test
    @DisplayName("la liste ne garde que les modèles des projets lisibles, filtre par nom et pagine")
    void listIsFilteredByRightThenPaged() {
        this.granted.add("p1:/experiment/read");
        Mockito.when(this.registry.findModels(this.tenant)).thenReturn(Flux.just(
                model("p1", "alpha"), model("p2", "beta"), model("p1", "gamma"), model("p1", "alphabet")));
        var page = this.manager.findModels(this.tenant, PageRequest.of(0, 2), Optional.empty()).block();
        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(page.getContent()).extracting(Model::getName).containsExactly("alpha", "gamma");
        var named = this.manager.findModels(this.tenant, PageRequest.of(0, 10), Optional.of("ALPHA")).block();
        assertThat(named.getContent()).extracting(Model::getName).containsExactly("alpha", "alphabet");
    }

    @Test
    @DisplayName("lecture : un identifiant sans projet ou un projet illisible rend vide (404), sans appeler MLflow")
    void unreadableIsAbsent() {
        assertThat(this.manager.findModelById(this.tenant, "sans-point").blockOptional()).isEmpty();
        assertThat(this.manager.findModelById(this.tenant, ".x").blockOptional()).isEmpty();
        assertThat(this.manager.findModelById(this.tenant, "p1.x").blockOptional()).isEmpty();
        Mockito.verifyNoInteractions(this.registry);
        this.granted.add("p1:/experiment/read");
        Mockito.when(this.registry.findModel(this.tenant, "p1", "x.y")).thenReturn(Mono.just(model("p1", "x.y")));
        assertThat(this.manager.findModelById(this.tenant, "p1.x.y").block().getName()).isEqualTo("x.y");
    }

    @Test
    @DisplayName("création : projet obligatoire, droit d'édition du projet AVANT tout contrôle du nom, nom et étiquettes contrôlés")
    void creation() {
        // Sans projet : le droit du locataire d'abord (403 sans lui), puis 400.
        assertThatThrownBy(() -> this.manager.createModel(this.tenant, model(null, "m")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("UNAUTHORIZED");
        this.granted.add("t-a:/experiment/edit");
        assertThatThrownBy(() -> this.manager.createModel(this.tenant, model(null, "m")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("project_id");
        // Sans droit, même un nom invalide rend le refus de droit : pas d'oracle.
        assertThatThrownBy(() -> this.manager.createModel(this.tenant, model("p1", "a/b")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("UNAUTHORIZED");
        this.granted.add("p1:/experiment/edit");
        assertThatThrownBy(() -> this.manager.createModel(this.tenant, model("p1", "a/b")).block()).hasMessageContaining("MODEL_INVALID");
        Model reserved = model("p1", "ok");
        reserved.setLabels(Map.of("graal.project", "p2"));
        assertThatThrownBy(() -> this.manager.createModel(this.tenant, reserved).block()).hasMessageContaining("reserved");
        Mockito.when(this.projects.findProjectById(this.tenant, "p1")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.manager.createModel(this.tenant, model("p1", "ok")).block()).hasMessageContaining("PROJECT_NOT_FOUND");
        Project project = new Project();
        project.setId("p1");
        Mockito.when(this.projects.findProjectById(this.tenant, "p1")).thenReturn(Mono.just(project));
        Mockito.when(this.registry.createModel(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        assertThat(this.manager.createModel(this.tenant, model("p1", "  ok ")).block().getName()).isEqualTo("ok");
    }

    @Test
    @DisplayName("modification : ni le projet ni l'identifiant ne changent")
    void updateKeepsTheProject() {
        this.granted.add("p1:/experiment/edit");
        Model moved = model("p2", "m");
        moved.setId("p1.m");
        assertThatThrownBy(() -> this.manager.updateModel(this.tenant, model("p1", "m"), moved).block()).hasMessageContaining("project_id");
    }

    @Test
    @DisplayName("version : source obligatoire (champ ou metadata.source), étape normalisée, source et run immuables")
    void versions() {
        this.granted.add("p1:/experiment/edit");
        Model model = model("p1", "m");
        assertThatThrownBy(() -> this.manager.createModelVersion(this.tenant, model, new ModelVersion()).block()).hasMessageContaining("source");
        ModelVersion fromConsole = new ModelVersion();
        Metadata metadata = new Metadata();
        metadata.set("source", "runs:/r1/model");
        metadata.set("run_id", "r1");
        metadata.set("stage", "staging");
        fromConsole.setMetadata(metadata);
        Mockito.when(this.registry.createVersion(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq(model), ArgumentMatchers.any()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        ModelVersion created = this.manager.createModelVersion(this.tenant, model, fromConsole).block();
        assertThat(created.getSource()).isEqualTo("runs:/r1/model");
        assertThat(created.getRunId()).isEqualTo("r1");
        assertThat(created.getStage()).isEqualTo("Staging");
        ModelVersion unknownStage = new ModelVersion();
        unknownStage.setSource("runs:/r1/model");
        unknownStage.setStage("Prod");
        assertThatThrownBy(() -> this.manager.createModelVersion(this.tenant, model, unknownStage).block()).hasMessageContaining("stage");

        ModelVersion current = new ModelVersion();
        current.setId("1");
        current.setSource("runs:/r1/model");
        current.setStage("None");
        ModelVersion resourced = new ModelVersion();
        resourced.setId("1");
        resourced.setSource("runs:/r2/model");
        assertThatThrownBy(() -> this.manager.updateModelVersion(this.tenant, model, current, resourced).block()).hasMessageContaining("source");

        ModelVersion staged = new ModelVersion();
        staged.setId("1");
        staged.setSource("runs:/r1/model");
        staged.setStage("None");
        Metadata stagedMetadata = new Metadata();
        stagedMetadata.set("stage", "Production");
        staged.setMetadata(stagedMetadata);
        staged.setAliases(List.of("champion"));
        ArgumentCaptor<ModelVersion> wanted = ArgumentCaptor.forClass(ModelVersion.class);
        Mockito.when(this.registry.updateVersion(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq(model), ArgumentMatchers.eq(current), wanted.capture()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(3)));
        this.manager.updateModelVersion(this.tenant, model, current, staged).block();
        assertThat(wanted.getValue().getStage()).isEqualTo("Production");
        staged.setAliases(List.of("latest"));
        assertThatThrownBy(() -> this.manager.updateModelVersion(this.tenant, model, current, staged).block()).hasMessageContaining("alias");
    }
}
