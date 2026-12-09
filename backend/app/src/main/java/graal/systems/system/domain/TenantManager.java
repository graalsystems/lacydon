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

import graal.systems.system.Style;
import graal.systems.system.adapter.StyleRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantManager implements TenantManagerInputPort {

    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final StyleRepositoryAdapter styleRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;
    private final graal.systems.system.adapter.RealmThemeAdapter realmThemeAdapter;
    /** Les themes de connexion installes dans Keycloak (deploy/keycloak, web/tools/keycloak-theme). */
    @org.springframework.beans.factory.annotation.Value("${graal.style.login-themes:graal,keycloak}")
    @lombok.Setter
    private java.util.List<String> loginThemes = java.util.List.of("graal", "keycloak");

    /** F9.11 : les cles de marque blanche reconnues ; les autres cles de metadata restent libres (legacy). */
    static final java.util.regex.Pattern COLOR = java.util.regex.Pattern.compile("^#[0-9A-Fa-f]{6}$");
    /** F9.11 (2026-10-11) : un nom d'hote DNS en minuscules, au moins deux etiquettes, sans port ni joker. */
    static final java.util.regex.Pattern DOMAIN = java.util.regex.Pattern.compile(
            "^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$");

    @Override
    public Mono<Tenant> findTenantByDomain(String host) {
        if (host == null || !DOMAIN.matcher(host.trim().toLowerCase(java.util.Locale.ROOT)).matches()) {
            return Mono.empty();
        }
        return this.styleRepositoryAdapter.findTenantIdByDomain(host.trim().toLowerCase(java.util.Locale.ROOT))
                .flatMap(this.tenantRegistryAdapter::findTenantById);
    }

    @Override
    public Mono<graal.systems.system.StyleLogo> findLogo(String tenantId) {
        return tenantId == null || tenantId.isBlank() ? Mono.empty() : this.styleRepositoryAdapter.findLogo(tenantId);
    }

    @Override
    public Mono<Style> putLogo(Tenant tenant, String contentType, byte[] content) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, Mono.defer(() -> {
                    java.util.Optional<String> problem = LogoValidator.problem(contentType, content);
                    if (problem.isPresent()) {
                        return Mono.error(graal.systems.system.StandardErrorCodes.STYLE_INVALID.wrapAsException(problem.get()));
                    }
                    String type = contentType.split(";")[0].trim().toLowerCase(java.util.Locale.ROOT);
                    java.time.Instant now = this.instantFactory.now();
                    String sha = LogoValidator.sha256(content);
                    return this.styleRepositoryAdapter.saveLogo(tenant, new graal.systems.system.StyleLogo(type, content, sha, now))
                            .then(Mono.defer(() -> this.findStyle(tenant)))
                            .flatMap(style -> {
                                style.setUpdated(now);
                                style.setMetadata(style.getMetadata() == null ? new graal.systems.core.Metadata() : style.getMetadata());
                                style.getMetadata().any().put("logo_url", graal.systems.system.PublicBrand.logoPath(tenant.getId(), sha));
                                return this.styleRepositoryAdapter.updateStyle(tenant, style);
                            });
                }));
    }

    @Override
    public Mono<Style> deleteLogo(Tenant tenant) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, Mono.defer(() -> this.styleRepositoryAdapter.deleteLogo(tenant)
                        .then(Mono.defer(() -> this.findStyle(tenant)))
                        .flatMap(style -> {
                            style.setUpdated(this.instantFactory.now());
                            if (style.getMetadata() != null) {
                                String current = text(style, "logo_url");
                                if (graal.systems.system.PublicBrand.isOwnLogoPath(current, tenant.getId())) {
                                    style.getMetadata().any().remove("logo_url");
                                }
                            }
                            return this.styleRepositoryAdapter.updateStyle(tenant, style);
                        })));
    }

    @Override
    public Mono<Tenant> findTenantById(String id) {
        return this.tenantRegistryAdapter.findTenantById(id);
    }

    @Override
    public Mono<Style> findStyle(Tenant tenant) {
        return this.styleRepositoryAdapter.findStyle(tenant).switchIfEmpty(Mono.just(new Style()));
    }

    @Override
    /** Balayage des écritures (2026-10-03) : l'habillage du locataire se modifiait par tout utilisateur ; /tenant/admin. */
    public Mono<Style> updateStyle(Tenant tenant, Style oldStyle, Style newStyle) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, Mono.defer(() -> {
                    java.util.Optional<String> problem = problem(newStyle, tenant.getId());
                    if (problem.isPresent()) {
                        return Mono.error(graal.systems.system.StandardErrorCodes.STYLE_INVALID.wrapAsException(problem.get()));
                    }
                    newStyle.setUpdated(this.instantFactory.now());
                    // F9.11 (2026-10-11) : le domaine personnalise, unique entre locataires ; le client de
                    // la console du realm l'admet en redirection AVANT l'ecriture (un echec n'ecrit rien).
                    String oldDomain = text(oldStyle, "custom_domain");
                    String newDomain = text(newStyle, "custom_domain");
                    if (newDomain != null) {
                        newDomain = newDomain.toLowerCase(java.util.Locale.ROOT);
                        newStyle.getMetadata().any().put("custom_domain", newDomain);
                    }
                    final String domain = newDomain;
                    boolean domainChanged = !java.util.Objects.equals(oldDomain, domain);
                    Mono<Void> unique = domain != null && domainChanged
                            ? this.styleRepositoryAdapter.findTenantIdByDomain(domain)
                            .filter(owner -> !owner.equals(tenant.getId()))
                            .flatMap(owner -> Mono.<Void>error(graal.systems.system.StandardErrorCodes.STYLE_INVALID
                                    .wrapAsException("custom_domain is already used by another tenant")))
                            : Mono.empty();
                    Mono<Void> redirects = domainChanged
                            ? Mono.defer(() -> this.realmThemeAdapter.applyCustomDomain(tenant, oldDomain, domain))
                            : Mono.empty();
                    // F9.11 : le theme de connexion vit dans le realm du locataire — reporte D'ABORD, et
                    // seulement s'il change ; un echec n'ecrit rien en base.
                    String before = text(oldStyle, "login_theme");
                    String after = text(newStyle, "login_theme");
                    Mono<Void> theme = after != null && !after.equals(before)
                            ? Mono.defer(() -> this.realmThemeAdapter.applyLoginTheme(tenant, after))
                            : Mono.empty();
                    return unique.then(redirects).then(theme).then(Mono.defer(() -> this.styleRepositoryAdapter.updateStyle(tenant, newStyle)));
                }));
    }

    static String text(Style style, String key) {
        if (style == null || style.getMetadata() == null || style.getMetadata().any() == null) {
            return null;
        }
        Object value = style.getMetadata().any().get(key);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    /**
     * F9.11 (2026-10-10) : la forme de la marque blanche d'un locataire — {@code brand_name} (1 a 64
     * caracteres), {@code logo_url} (https sans identifiants — que la CSP de la console ne laisse pas afficher —, ou le chemin du logo televerse), {@code primary_color} ({@code #RRGGBB}),
     * {@code login_theme} (un theme installe : {@code graal.style.login-themes}), {@code custom_domain}
     * (un nom d'hote, 2026-10-11).
     */
    java.util.Optional<String> problem(Style style) {
        return problem(style, null);
    }

    java.util.Optional<String> problem(Style style, String tenantId) {
        String brand = text(style, "brand_name");
        if (brand != null && brand.length() > 64) {
            return java.util.Optional.of("brand_name is longer than 64 characters");
        }
        String logo = text(style, "logo_url");
        // Le logo televerse (PUT /style/logo) : le chemin same-origin de CE locataire, seul a passer la CSP.
        if (logo != null && !graal.systems.system.PublicBrand.isOwnLogoPath(logo, tenantId)) {
            try {
                java.net.URI uri = java.net.URI.create(logo);
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                    return java.util.Optional.of("logo_url must be an https URL without credentials");
                }
            } catch (IllegalArgumentException e) {
                return java.util.Optional.of("logo_url is not a URL");
            }
        }
        String color = text(style, "primary_color");
        if (color != null && !COLOR.matcher(color).matches()) {
            return java.util.Optional.of("primary_color must be #RRGGBB");
        }
        String theme = text(style, "login_theme");
        if (theme != null && !this.loginThemes.contains(theme)) {
            return java.util.Optional.of("login_theme must be one of " + String.join(", ", this.loginThemes));
        }
        String domain = text(style, "custom_domain");
        if (domain != null && !DOMAIN.matcher(domain.toLowerCase(java.util.Locale.ROOT)).matches()) {
            return java.util.Optional.of("custom_domain must be a DNS host name (no scheme, port, path or wildcard)");
        }
        return java.util.Optional.empty();
    }
}
