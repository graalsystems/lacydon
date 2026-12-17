package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.IdentityProviderTypes;
import jakarta.ws.rs.core.Response;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.resource.AuthenticationManagementResource;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.AuthenticationExecutionInfoRepresentation;
import org.keycloak.representations.idm.AuthenticationFlowRepresentation;
import org.keycloak.representations.idm.IdentityProviderMapperRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ADR 0129 (2026-12-17) : la LIAISON AUTOMATIQUE, par adresse électronique, des comptes existants d'un realm de
 * locataire au premier passage par un fournisseur d'identité DÉCLARÉ PAR L'EXPLOITANT
 * ({@code api.declaredIdentityProviders}, {@code linkExistingAccountsByEmail: true}).
 *
 * <p>Sans elle, un compte local qui porte déjà l'adresse d'un utilisateur du SSO voit, à sa première connexion par ce
 * SSO, l'étape « ce compte existe déjà, le lier ? » de Keycloak (flux {@code first broker login}, adresse non tenue
 * pour vérifiée). Avec elle :</p>
 * <ul>
 *   <li>le fournisseur porte {@code trustEmail: true} (l'adresse du SSO est tenue pour vérifiée) et
 *       {@code firstBrokerLoginFlowAlias} = {@value #FLOW} ;</li>
 *   <li>{@value #FLOW} : {@code idp-create-user-if-unique} (ALTERNATIVE — aucun compte de même adresse : création ;
 *       sinon il note le compte existant et passe la main) PUIS {@code idp-auto-link} (ALTERNATIVE — ce compte est
 *       relié SANS revue de profil, sans formulaire, sans courriel de confirmation). C'est la recette de la
 *       documentation de Keycloak. {@code idp-detect-existing-broker-user} n'y a PAS sa place : derrière
 *       {@code idp-create-user-if-unique}, il trouve le compte déjà noté, rend « tenté », et une exécution REQUIRED
 *       tentée fait échouer la connexion (« Invalid username or password », mesuré sur Keycloak 26.7.4) ;</li>
 *   <li>un mappeur {@value #USERNAME_MAPPER} ({@code oidc-username-idp-mapper}, {@code ${CLAIM.email}}) : le nom
 *       d'utilisateur importé EST l'adresse. Keycloak cherche le compte existant par adresse PUIS par nom
 *       d'utilisateur ; sans ce mappeur, un {@code preferred_username} du SSO égal au nom d'un compte local d'une
 *       AUTRE adresse le relierait. Avec lui, les deux recherches portent sur l'adresse.</li>
 * </ul>
 *
 * <p><strong>Ce n'est sûr QUE parce que le fournisseur est déclaré dans git par l'exploitant</strong> (revue et
 * fusion humaines du chart) <strong>et que ses adresses sont vérifiées en amont</strong> (le SSO de Diametral, adossé à
 * Entra). Sur un fournisseur quelconque, c'est une prise de compte : qui contrôle une adresse chez l'IdP — ou un IdP
 * qui n'en vérifie aucune — entre dans le compte local de même adresse, administrateur du locataire compris. D'où :
 * rien de cela n'est atteignable par l'API publique ({@code POST/PATCH /api/v1/identity-providers}) —
 * {@link KeycloakFederation#identityProvider} pose toujours {@code trustEmail: false} et
 * {@code first broker login}, aucune clé de {@code metadata} ne le demande, et le port d'entrée du domaine n'expose
 * pas cette convergence. Un PATCH par l'API d'un fournisseur déclaré retire donc la liaison jusqu'au tour suivant de
 * la réconciliation (le sens sûr).</p>
 *
 * <p>Convergence : un fournisseur du realm qui porte {@value #FLOW} sans être dans l'ensemble déclaré (entrée retirée
 * ou passée à {@code false}) revient à {@code first broker login} et {@code trustEmail: false}. Rien d'autre n'est
 * touché, rien n'est supprimé (ni fournisseur, ni flux, ni mappeur). Rien n'est écrit quand le realm est conforme.</p>
 */
@Slf4j
public final class KeycloakTrustedBrokerLogin {

    public static final String FLOW = "graal-trusted-broker-login";
    static final String DEFAULT_FLOW = "first broker login";
    static final String CREATE_IF_UNIQUE = "idp-create-user-if-unique";
    static final String AUTO_LINK = "idp-auto-link";
    static final String USERNAME_MAPPER = "graal-username-from-email";
    static final String USERNAME_MAPPER_TYPE = "oidc-username-idp-mapper";
    static final Map<String, String> USERNAME_MAPPER_CONFIG = Map.of("template", "${CLAIM.email}", "syncMode", "INHERIT", "target", "LOCAL");
    static final String ALTERNATIVE = "ALTERNATIVE";

    private KeycloakTrustedBrokerLogin() {
    }

    /**
     * Un tour sur le realm : les fournisseurs {@code linked} (alias = id graal) relient les comptes existants par
     * adresse ; si {@code revokeOthers}, tout AUTRE fournisseur qui porte {@value #FLOW} est rendu au flux par défaut.
     * Rend les changements faits (vide : rien écrit).
     */
    static List<String> converge(RealmResource realm, Set<String> linked, boolean revokeOthers) {
        List<String> changes = new ArrayList<>();
        List<IdentityProviderRepresentation> providers = realm.identityProviders().findAll();
        boolean flowChecked = false;
        for (String alias : linked) {
            Optional<IdentityProviderRepresentation> found = providers.stream().filter(p -> alias.equals(p.getAlias())).findFirst();
            if (found.isEmpty()) {
                log.warn("fournisseur d'identité {} absent du realm {} : liaison par adresse non posée", alias, realm.toRepresentation().getRealm());
                continue;
            }
            if (!flowChecked) {
                changes.addAll(ensureFlow(realm.flows()));
                flowChecked = true;
            }
            IdentityProviderRepresentation idp = found.get();
            IdentityProviderResource resource = realm.identityProviders().get(alias);
            if (!FLOW.equals(idp.getFirstBrokerLoginFlowAlias()) || !Boolean.TRUE.equals(idp.isTrustEmail())) {
                IdentityProviderRepresentation full = resource.toRepresentation();
                full.setTrustEmail(true);
                full.setFirstBrokerLoginFlowAlias(FLOW);
                resource.update(full);
                changes.add("fournisseur " + alias + " : trustEmail, premier passage par " + FLOW);
            }
            if (IdentityProviderTypes.isOidc(idp.getProviderId())) {
                ensureUsernameMapper(resource, alias).ifPresent(changes::add);
            }
        }
        if (revokeOthers) {
            for (IdentityProviderRepresentation idp : providers) {
                if (linked.contains(idp.getAlias()) || !FLOW.equals(idp.getFirstBrokerLoginFlowAlias())) {
                    continue;
                }
                IdentityProviderResource resource = realm.identityProviders().get(idp.getAlias());
                IdentityProviderRepresentation full = resource.toRepresentation();
                full.setTrustEmail(false);
                full.setFirstBrokerLoginFlowAlias(DEFAULT_FLOW);
                resource.update(full);
                changes.add("fournisseur " + idp.getAlias() + " : liaison par adresse RETIRÉE (non déclarée), " + DEFAULT_FLOW);
            }
        }
        return changes;
    }

    /** Crée {@value #FLOW} s'il manque, complète ses exécutions et leurs exigences. Rend les changements faits. */
    static List<String> ensureFlow(AuthenticationManagementResource flows) {
        List<String> changes = new ArrayList<>();
        boolean exists = flows.getFlows().stream().anyMatch(f -> FLOW.equals(f.getAlias()));
        if (!exists) {
            AuthenticationFlowRepresentation top = new AuthenticationFlowRepresentation();
            top.setAlias(FLOW);
            top.setDescription("graal (ADR 0129) : premier passage par un fournisseur DÉCLARÉ PAR L'EXPLOITANT — création, "
                    + "ou liaison automatique du compte existant de même adresse");
            top.setProviderId("basic-flow");
            top.setTopLevel(true);
            top.setBuiltIn(false);
            try (Response created = flows.createFlow(top)) {
                if (created.getStatus() / 100 != 2) {
                    throw new IllegalStateException("flux " + FLOW + " non créé : " + created.getStatus());
                }
            }
            changes.add("flux " + FLOW + " créé");
        }
        List<AuthenticationExecutionInfoRepresentation> executions = executions(flows, FLOW);
        boolean added = false;
        // Dans l'ordre : la création si unique AVANT la liaison (qui lit le compte existant qu'elle a noté).
        for (String provider : List.of(CREATE_IF_UNIQUE, AUTO_LINK)) {
            if (executions.stream().noneMatch(e -> e.getLevel() == 0 && provider.equals(e.getProviderId()))) {
                flows.addExecution(FLOW, Map.of("provider", provider));
                added = true;
            }
        }
        if (added) {
            executions = executions(flows, FLOW);
            if (exists) {
                changes.add("flux " + FLOW + " : exécutions complétées");
            }
        }
        // Une exécution ajoutée naît DISABLED : les exigences sont posées (ou rétablies) ici.
        for (AuthenticationExecutionInfoRepresentation execution : executions) {
            boolean ours = execution.getLevel() == 0
                    && (CREATE_IF_UNIQUE.equals(execution.getProviderId()) || AUTO_LINK.equals(execution.getProviderId()));
            if (ours && !ALTERNATIVE.equals(execution.getRequirement())) {
                execution.setRequirement(ALTERNATIVE);
                flows.updateExecutions(FLOW, execution);
                if (exists && !added) {
                    changes.add("flux " + FLOW + " : " + label(execution) + " → " + ALTERNATIVE);
                }
            }
        }
        return changes;
    }

    private static String label(AuthenticationExecutionInfoRepresentation execution) {
        return execution.getProviderId() != null ? execution.getProviderId() : execution.getDisplayName();
    }

    private static List<AuthenticationExecutionInfoRepresentation> executions(AuthenticationManagementResource flows, String alias) {
        try {
            List<AuthenticationExecutionInfoRepresentation> executions = flows.getExecutions(alias);
            return executions == null ? List.of() : executions;
        } catch (jakarta.ws.rs.NotFoundException e) {
            return List.of();
        }
    }

    /** Le nom d'utilisateur importé = l'adresse (voir la classe). Rend le changement fait, vide si conforme. */
    private static Optional<String> ensureUsernameMapper(IdentityProviderResource resource, String alias) {
        List<IdentityProviderMapperRepresentation> mappers = resource.getMappers();
        Optional<IdentityProviderMapperRepresentation> existing = mappers == null ? Optional.empty()
                : mappers.stream().filter(m -> USERNAME_MAPPER.equals(m.getName())).findFirst();
        if (existing.isEmpty()) {
            IdentityProviderMapperRepresentation mapper = new IdentityProviderMapperRepresentation();
            mapper.setName(USERNAME_MAPPER);
            mapper.setIdentityProviderAlias(alias);
            mapper.setIdentityProviderMapper(USERNAME_MAPPER_TYPE);
            mapper.setConfig(new HashMap<>(USERNAME_MAPPER_CONFIG));
            try (Response created = resource.addMapper(mapper)) {
                if (created.getStatus() / 100 != 2) {
                    throw new IllegalStateException("mappeur " + USERNAME_MAPPER + " non créé : " + created.getStatus());
                }
            }
            return Optional.of("fournisseur " + alias + " : mappeur " + USERNAME_MAPPER + " créé");
        }
        IdentityProviderMapperRepresentation mapper = existing.get();
        Map<String, String> config = new HashMap<>(mapper.getConfig() == null ? Map.of() : mapper.getConfig());
        boolean conform = USERNAME_MAPPER_TYPE.equals(mapper.getIdentityProviderMapper())
                && USERNAME_MAPPER_CONFIG.entrySet().stream().allMatch(e -> Objects.equals(e.getValue(), config.get(e.getKey())));
        if (conform) {
            return Optional.empty();
        }
        config.putAll(USERNAME_MAPPER_CONFIG);
        mapper.setIdentityProviderMapper(USERNAME_MAPPER_TYPE);
        mapper.setConfig(config);
        resource.update(mapper.getId(), mapper);
        return Optional.of("fournisseur " + alias + " : mappeur " + USERNAME_MAPPER + " rétabli");
    }
}
