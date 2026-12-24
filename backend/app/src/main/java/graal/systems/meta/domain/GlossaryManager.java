package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.GlossaryTermAsset;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.GlossaryRepositoryAdapter;
import graal.systems.meta.port.GlossaryManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.UUID;

/**
 * The tenant's business glossary (2026-10-19). A term belongs to the TENANT, not to a layer:
 * reading is {@code /catalog/read}, writing {@code /catalog/edit}, on the tenant (an assignment at
 * tenant level, roles Catalog Reader / Contributor / Owner). A name is unique in the tenant (case-
 * insensitive): 409. Attaching to a table or column is done through its PATCH
 * ({@code glossary_terms}), under the permission of ITS layer.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class GlossaryManager implements GlossaryManagerInputPort {

    static final int MAX_NAME = 255;
    static final int MAX_SYNONYMS = 20;

    private final GlossaryRepositoryAdapter repository;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;

    private <T> Mono<T> onTenant(Tenant tenant, String permission, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, tenant.getId(), permission, work);
    }

    @Override
    public Flux<GlossaryTerm> findTerms(Tenant tenant, String search, int limit) {
        int bounded = Math.min(Math.max(limit, 1), 500);
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, tenant.getId(), CommonActions.CATALOG_READ,
                Flux.defer(() -> this.repository.findTerms(tenant, search, bounded)));
    }

    @Override
    public Mono<GlossaryTerm> findTermById(Tenant tenant, String id) {
        return onTenant(tenant, CommonActions.CATALOG_READ, Mono.defer(() -> this.repository.findTermById(tenant, id)));
    }

    static GlossaryTerm validate(GlossaryTerm term) {
        String name = term.getName() == null ? "" : term.getName().strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw CatalogGovernance.invalid("name", term.getName());
        }
        term.setName(name);
        if (term.getSynonyms() != null) {
            LinkedHashSet<String> synonyms = new LinkedHashSet<>();
            for (String s : term.getSynonyms()) {
                if (s != null && !s.isBlank()) {
                    if (s.strip().length() > MAX_NAME) {
                        throw CatalogGovernance.invalid("synonym", s);
                    }
                    synonyms.add(s.strip());
                }
            }
            if (synonyms.size() > MAX_SYNONYMS) {
                throw CatalogGovernance.invalid("synonyms", synonyms.size() + " synonyms (at most " + MAX_SYNONYMS + ")");
            }
            term.setSynonyms(synonyms.isEmpty() ? null : new ArrayList<>(synonyms));
        }
        term.setOwner(CatalogGovernance.principal("owner", term.getOwner()));
        return term;
    }

    /** The name is free, or taken by this same term. */
    private Mono<GlossaryTerm> unique(Tenant tenant, GlossaryTerm term) {
        return this.repository.findTermByName(tenant, term.getName())
                .filter(existing -> !existing.getId().equals(term.getId()))
                .flatMap(existing -> Mono.<GlossaryTerm>error(new graal.systems.meta.GlossaryTermConflictException(term.getName())))
                .switchIfEmpty(Mono.just(term));
    }

    @Override
    public Mono<GlossaryTerm> createTerm(Tenant tenant, GlossaryTerm term) {
        return onTenant(tenant, CommonActions.CATALOG_EDIT, Mono.defer(() -> {
            validate(term);
            term.setId(UUID.randomUUID().toString());
            term.setCreated(this.instantFactory.now());
            term.setUpdated(term.getCreated());
            return unique(tenant, term).flatMap(t -> this.repository.createTerm(tenant, t));
        }));
    }

    @Override
    public Mono<java.util.Map<String, Object>> importAtlas(Tenant tenant, Mono<tools.jackson.databind.JsonNode> body) {
        return onTenant(tenant, CommonActions.CATALOG_EDIT, Mono.defer(() -> body
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .flatMap(json -> {
                    AtlasTranslator.Translation translation;
                    try {
                        translation = AtlasTranslator.translate(json);
                    } catch (IllegalArgumentException e) {
                        return Mono.error(CatalogGovernance.invalid("atlas", e.getMessage()));
                    }
                    translation.terms().forEach(GlossaryManager::validate);
                    return Flux.fromIterable(translation.terms())
                            .concatMap(term -> translation.dryRun() ? Mono.just(imported(term.getName(), "proposed", null))
                                    : this.repository.findTermByName(tenant, term.getName())
                                    .map(existing -> imported(existing.getName(), "exists", existing.getId()))
                                    .switchIfEmpty(Mono.defer(() -> {
                                        term.setId(UUID.randomUUID().toString());
                                        term.setCreated(this.instantFactory.now());
                                        term.setUpdated(term.getCreated());
                                        return this.repository.createTerm(tenant, term)
                                                .map(created -> imported(created.getName(), "created", created.getId()));
                                    })))
                            .collectList()
                            .map(terms -> {
                                java.util.Map<String, Object> report = new java.util.LinkedHashMap<>();
                                report.put("dry_run", translation.dryRun());
                                report.put("terms", terms);
                                report.put("classifications", translation.classifications());
                                report.put("untranslated", translation.untranslated());
                                return report;
                            });
                })));
    }

    private static java.util.Map<String, Object> imported(String name, String action, String id) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("name", name);
        m.put("action", action);
        if (id != null) {
            m.put("id", id);
        }
        return m;
    }

    @Override
    public Mono<GlossaryTerm> updateTerm(Tenant tenant, GlossaryTerm oldTerm, GlossaryTerm newTerm) {
        return onTenant(tenant, CommonActions.CATALOG_EDIT, Mono.defer(() -> {
            // like MetaManager: identity and creation date never come from the patch
            newTerm.setId(oldTerm.getId());
            newTerm.setCreated(oldTerm.getCreated());
            newTerm.setUpdated(this.instantFactory.now());
            validate(newTerm);
            return unique(tenant, newTerm).flatMap(t -> this.repository.updateTerm(tenant, t));
        }));
    }

    @Override
    public Mono<GlossaryTerm> deleteTerm(Tenant tenant, String id) {
        return onTenant(tenant, CommonActions.CATALOG_EDIT, Mono.defer(() -> this.repository.findTermById(tenant, id)
                .flatMap(t -> this.repository.deleteTerm(tenant, t.getId()).thenReturn(t))));
    }

    @Override
    public Flux<GlossaryTermAsset> findAssets(Tenant tenant, String id) {
        return findTermById(tenant, id)
                .switchIfEmpty(Mono.error(() -> new graal.systems.core.NothingWrittenException(StandardErrorCodes.GLOSSARY_TERM_NOT_FOUND.getError())))
                .flatMapMany(term -> this.repository.findAssets(tenant, term.getId()))
                // an asset is only shown if its TABLE can be read: the glossary reveals nothing more than browsing
                .collectList()
                .flatMapMany(assets -> this.rbacService.grantedResources(tenant, CommonActions.CATALOG, CommonActions.CATALOG_READ)
                        .flatMapIterable(granted -> assets.stream()
                                .filter(a -> granted.covers(a.tableId(), a.databaseId(), a.layerId()))
                                .toList()));
    }
}
