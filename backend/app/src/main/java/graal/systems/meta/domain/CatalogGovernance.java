package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Field;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.CatalogPrincipal;
import graal.systems.core.catalog.GlossaryTermRef;
import graal.systems.core.catalog.TableCertification;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.GlossaryRepositoryAdapter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The governance rules of a table and a field (2026-10-19), applied to EVERY write
 * (creation and PATCH), whoever the caller:
 * <ul>
 *   <li>tags: lowercase, {@code [a-z0-9_.:-]}, 64 characters, 50 at most, no duplicates;</li>
 *   <li>owner and stewards: {@code user} or {@code group}, non-empty identifier (50 stewards at most);</li>
 *   <li>certification: {@code certified}, {@code deprecated} or {@code none}; the AUTHOR and DATE are set
 *       by the server when the status changes, never taken from the body;</li>
 *   <li>classification of a column: closed list ({@link Field#CLASSIFICATIONS});</li>
 *   <li>glossary terms: identifiers of the tenant (400 otherwise); the name is re-read;</li>
 *   <li>engine reference, full name, state, properties: set by the synchronization, RESTORED from
 *       the old table on a PATCH (like the identifier): they designate what the preview and the
 *       statistics read, a client must not be able to point them elsewhere.</li>
 * </ul>
 * A refused value: 400 {@code INVALID_GOVERNANCE}.
 */
final class CatalogGovernance {

    static final Pattern TAG = Pattern.compile("[a-z0-9_.:-]{1,64}");
    static final int MAX_TAGS = 50;
    static final int MAX_STEWARDS = 50;
    static final int MAX_NOTE = 2000;

    private CatalogGovernance() {
    }

    static InternalException invalid(String what, Object value) {
        return StandardErrorCodes.INVALID_GOVERNANCE.wrapAsException(what, String.valueOf(value));
    }

    static List<String> tags(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Set<String> tags = new LinkedHashSet<>();
        for (String t : raw) {
            String tag = t == null ? "" : t.strip().toLowerCase(Locale.ROOT);
            if (!TAG.matcher(tag).matches()) {
                throw invalid("tag", t);
            }
            tags.add(tag);
        }
        if (tags.size() > MAX_TAGS) {
            throw invalid("tags", tags.size() + " tags (at most " + MAX_TAGS + ")");
        }
        return new ArrayList<>(tags);
    }

    static CatalogPrincipal principal(String what, CatalogPrincipal p) {
        if (p == null) {
            return null;
        }
        if (p.type() == null || !CatalogPrincipal.TYPES.contains(p.type()) || p.id() == null || p.id().isBlank() || p.id().length() > 255) {
            throw invalid(what, p.type() + ":" + p.id());
        }
        return new CatalogPrincipal(p.type(), p.id().strip());
    }

    static List<CatalogPrincipal> stewards(List<CatalogPrincipal> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Map<String, CatalogPrincipal> distinct = new LinkedHashMap<>();
        for (CatalogPrincipal p : raw) {
            CatalogPrincipal ok = principal("steward", p);
            distinct.put(ok.key(), ok);
        }
        if (distinct.size() > MAX_STEWARDS) {
            throw invalid("stewards", distinct.size() + " stewards (at most " + MAX_STEWARDS + ")");
        }
        return new ArrayList<>(distinct.values());
    }

    /** The written certification: author and date come only from the server, and only when the status changes. */
    static TableCertification certification(TableCertification old, TableCertification requested, String actor, Instant now) {
        if (requested == null || requested.status() == null) {
            return null;
        }
        if (!TableCertification.STATUSES.contains(requested.status())) {
            throw invalid("certification", requested.status());
        }
        if (requested.note() != null && requested.note().length() > MAX_NOTE) {
            throw invalid("certification note", requested.note().length() + " characters (at most " + MAX_NOTE + ")");
        }
        if (old != null && Objects.equals(old.status(), requested.status())) {
            return new TableCertification(requested.status(), requested.note(), old.by(), old.at());
        }
        return new TableCertification(requested.status(), requested.note(), actor, now);
    }

    static String classification(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String c = raw.strip().toLowerCase(Locale.ROOT);
        if (!Field.CLASSIFICATIONS.contains(c)) {
            throw invalid("classification", raw);
        }
        return c;
    }

    /** The requested terms, re-read in the tenant (id, name); an unknown identifier: 400. */
    static Mono<List<GlossaryTermRef>> terms(GlossaryRepositoryAdapter glossary, Tenant tenant, List<GlossaryTermRef> raw) {
        if (raw == null || raw.isEmpty()) {
            return Mono.just(List.of());
        }
        Set<String> ids = new LinkedHashSet<>();
        for (GlossaryTermRef ref : raw) {
            if (ref == null || ref.id() == null || ref.id().isBlank()) {
                return Mono.error(invalid("glossary_terms", ref == null ? null : ref.name()));
            }
            ids.add(ref.id().strip());
        }
        if (ids.size() > MAX_TAGS) {
            return Mono.error(invalid("glossary_terms", ids.size() + " terms (at most " + MAX_TAGS + ")"));
        }
        return glossary.findTermsByIds(tenant, ids).collectMap(GlossaryTerm::getId).flatMap(found -> {
            List<GlossaryTermRef> refs = new ArrayList<>();
            for (String id : ids) {
                GlossaryTerm term = found.get(id);
                if (term == null) {
                    return Mono.error(invalid("glossary_terms", id));
                }
                refs.add(new GlossaryTermRef(term.getId(), term.getName()));
            }
            return Mono.just(refs);
        });
    }

    /** Prepares a table to be written: governance validated, engine fields restored from {@code old} (null: creation). */
    static Mono<Table> table(GlossaryRepositoryAdapter glossary, Tenant tenant, Table old, Table table, Instant now) {
        return Mono.defer(() -> {
            table.setTags(tags(table.getTags()));
            table.setOwner(principal("owner", table.getOwner()));
            table.setStewards(stewards(table.getStewards()));
            if (old != null) {
                table.setEngine(old.getEngine());
                table.setQualifiedName(old.getQualifiedName());
                table.setStatus(old.getStatus());
                table.setDroppedAt(old.getDroppedAt());
                table.setProperties(old.getProperties());
                table.setEngineMetadataLocation(old.getEngineMetadataLocation());
                table.setEngineUuid(old.getEngineUuid());
            } else {
                // a manual creation has no engine reference: only the synchronization sets one
                table.setEngine(null);
                table.setQualifiedName(null);
                table.setStatus("active");
                table.setDroppedAt(null);
                table.setProperties(null);
                table.setEngineMetadataLocation(null);
                table.setEngineUuid(null);
            }
            return actor().defaultIfEmpty("").flatMap(actor -> {
                table.setCertification(certification(old == null ? null : old.getCertification(), table.getCertification(),
                        actor.isEmpty() ? null : actor, now));
                return terms(glossary, tenant, table.getGlossaryTerms()).map(refs -> {
                    table.setGlossaryTerms(refs.isEmpty() ? null : refs);
                    return table;
                });
            });
        });
    }

    /** Prepares a field to be written; state, Trino type and position restored from {@code old} (the engine sets them). */
    static Mono<Field> field(GlossaryRepositoryAdapter glossary, Tenant tenant, Field old, Field field) {
        return Mono.defer(() -> {
            field.setTags(tags(field.getTags()));
            field.setClassification(classification(field.getClassification()));
            if (old != null) {
                field.setStatus(old.getStatus());
                field.setDroppedAt(old.getDroppedAt());
                field.setTrinoType(old.getTrinoType());
                field.setPosition(old.getPosition());
            } else {
                // a manual creation carries neither Trino type nor position: only the synchronization sets them
                // (security review of 2026-10-20; the client could choose them)
                field.setStatus("active");
                field.setDroppedAt(null);
                field.setTrinoType(null);
                field.setPosition(null);
            }
            return terms(glossary, tenant, field.getGlossaryTerms()).map(refs -> {
                field.setGlossaryTerms(refs.isEmpty() ? null : refs);
                return field;
            });
        });
    }

    /** The author of an action: the token's internal user, otherwise the client ({@code azp}) or the subject. */
    static Mono<String> actor() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> Mono.justOrEmpty(actorOf(a)));
    }

    static String actorOf(Authentication a) {
        if (a instanceof InternalAuthentication internal && internal.getUser() != null && internal.getUser().getId() != null) {
            return internal.getUser().getId();
        }
        if (a != null && a.getPrincipal() instanceof Jwt jwt) {
            String azp = jwt.getClaimAsString("azp");
            return azp != null && !azp.isBlank() ? azp : jwt.getSubject();
        }
        return a == null ? null : a.getName();
    }
}
