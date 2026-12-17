// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.IdentityProviderTypes;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR 0129 : les fournisseurs d'identité DÉCLARÉS par le déploiement. Le VRAI {@link IdentityProviderManager} (le chemin
 * de l'API : contrôles de forme, Keycloak puis base, un seul renvoi d'office), une base en mémoire, Keycloak simulé.
 * Créé s'il manque, rapproché s'il diffère, RIEN écrit s'il est conforme, JAMAIS rien supprimé, aucun secret.
 */
class DeclaredIdentityProvidersTest {

    static final String DISCOVERY = "https://sso.shared.diametral.com/realms/platform/.well-known/openid-configuration";
    static final String SSO = """
            {"tenant": "diametral", "name": "SSO Diametral", "type": "keycloak-oidc", "clientId": "graal-data",
             "discoveryUrl": "%s", "defaultScope": "openid email profile", "autoRedirect": true, "linkExistingAccountsByEmail": true}
            """.formatted(DISCOVERY);

    private final InMemoryIdentityProviderStore store = new InMemoryIdentityProviderStore();
    private final RemoteIdentityProviderRegistryAdapter keycloak = mock(RemoteIdentityProviderRegistryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private final TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
    private final IdentityProviderManager manager = new IdentityProviderManager(new DefaultInstantFactory(), this.store, this.keycloak, this.rbac);
    private final Tenant diametral = tenant("diametral", "diametral");
    private final List<Set<String>> linkedSeen = new ArrayList<>();
    private final List<Boolean> revokeSeen = new ArrayList<>();

    static Tenant tenant(String id, String name) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setName(name);
        tenant.setRealm(id);
        return tenant;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(call -> call.getArgument(4));
        when(this.rbac.hasAnyPermissions(any(Tenant.class), anyList())).thenReturn(Mono.just(true));
        when(this.keycloak.createIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(this.keycloak.updateIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(this.keycloak.deleteIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(this.keycloak.redirectByDefault(any(), any())).thenReturn(Mono.empty());
        doAnswer(call -> {
            this.linkedSeen.add(call.getArgument(1));
            this.revokeSeen.add(call.getArgument(2));
            return Mono.just(List.<String>of());
        }).when(this.keycloak).convergeEmailLinking(any(), any(), anyBoolean());
        when(this.tenants.findTenantById(anyString())).thenReturn(Mono.empty());
        when(this.tenants.findTenantById("diametral")).thenReturn(Mono.just(this.diametral));
        when(this.tenants.findTenants()).thenReturn(Flux.just(this.diametral));
    }

    private DeclaredIdentityProviders reconciler(String json) {
        return reconciler(json, LeaderElection.ALWAYS);
    }

    private DeclaredIdentityProviders reconciler(String json, LeaderElection leadership) {
        return new DeclaredIdentityProviders(this.manager, this.keycloak, this.tenants, leadership, new DefaultInstantFactory(),
                DeclaredIdentityProviders.parse(json), Duration.ofMinutes(5), "");
    }

    private IdentityProvider only(String name) {
        List<IdentityProvider> found = this.store.of(this.diametral).values().stream().filter(p -> name.equals(p.getName())).toList();
        assertThat(found).hasSize(1);
        return found.get(0);
    }

    private IdentityProvider entra(boolean autoRedirect) {
        IdentityProvider entra = new IdentityProvider();
        entra.setId("entra");
        entra.setTenantId("diametral");
        entra.setType("oidc");
        entra.setName("Microsoft Entra (Diametral)");
        entra.setClientId("entra-app");
        entra.setClientSecret("vrai-secret-entra");
        Metadata metadata = new Metadata();
        metadata.set("discovery_url", "https://login.microsoftonline.com/x/v2.0/.well-known/openid-configuration");
        if (autoRedirect) {
            metadata.set(IdentityProviderTypes.AUTO_REDIRECT, true);
        }
        entra.setMetadata(metadata);
        return entra;
    }

    // ── La liste ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("liste : une entrée complète est lue ; vide, illisible ou pas une liste : aucune entrée (le démarrage ne casse pas)")
    void parse() {
        List<DeclaredIdentityProviders.Declared> entries = DeclaredIdentityProviders.parse("[" + SSO + "]");
        assertThat(entries).containsExactly(new DeclaredIdentityProviders.Declared("diametral", "SSO Diametral", "keycloak-oidc",
                "graal-data", DISCOVERY, "openid email profile", true, true));
        assertThat(DeclaredIdentityProviders.parse("")).isEmpty();
        assertThat(DeclaredIdentityProviders.parse(null)).isEmpty();
        assertThat(DeclaredIdentityProviders.parse("[]")).isEmpty();
        assertThat(DeclaredIdentityProviders.parse("{pas du json")).isEmpty();
        assertThat(DeclaredIdentityProviders.parse(SSO)).as("un objet seul, pas une liste").isEmpty();
        assertThat(DeclaredIdentityProviders.parse("[{\"tenant\":\"t\",\"name\":\"n\",\"type\":\"oidc\",\"clientId\":\"c\",\"discoveryUrl\":\""
                + DISCOVERY + "\"}]")).singleElement().satisfies(e -> {
            assertThat(e.autoRedirect()).isFalse();
            assertThat(e.linkExistingAccountsByEmail()).isFalse();
            assertThat(e.defaultScope()).isNull();
        });
    }

    @Test
    @DisplayName("liste : aucun secret par les valeurs, types à vrai secret refusés, champ inconnu, champ manquant, doublon : entrée ignorée, les autres restent")
    void invalidEntriesAreIgnoredOneByOne() {
        String base = "\"tenant\":\"diametral\",\"type\":\"keycloak-oidc\",\"clientId\":\"graal-data\",\"discoveryUrl\":\"" + DISCOVERY + "\"";
        String json = "[" + String.join(",",
                "{" + base + ",\"name\":\"secret\",\"clientSecret\":\"s3cr3t\"}",
                "{" + base + ",\"name\":\"secret2\",\"client_secret\":\"s3cr3t\"}",
                "{\"tenant\":\"diametral\",\"name\":\"saml\",\"type\":\"saml\",\"clientId\":\"x\",\"discoveryUrl\":\"" + DISCOVERY + "\"}",
                "{\"tenant\":\"diametral\",\"name\":\"google\",\"type\":\"google\",\"clientId\":\"x\",\"discoveryUrl\":\"" + DISCOVERY + "\"}",
                "{" + base + ",\"name\":\"faute\",\"autoRedirection\":true}",
                "{\"tenant\":\"diametral\",\"name\":\"sans-url\",\"type\":\"oidc\",\"clientId\":\"x\"}",
                "{" + base + ",\"name\":\"drapeau\",\"autoRedirect\":\"oui\"}",
                "{\"tenant\":\"diametral\",\"name\":\"url\",\"type\":\"oidc\",\"clientId\":\"x\",\"discoveryUrl\":\"ftp://sso\"}",
                "\"pas un objet\"",
                "{" + base + ",\"name\":\"bon\"}",
                "{" + base + ",\"name\":\"bon\"}") + "]";
        assertThat(DeclaredIdentityProviders.parse(json)).extracting(DeclaredIdentityProviders.Declared::name).containsExactly("bon");
    }

    // ── La réconciliation ───────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("absent : créé par le chemin de l'API — Keycloak, renvoi d'office, base ; client public, secret de convention, liaison demandée")
    void createdWhenMissing() {
        List<String> changes = reconciler("[" + SSO + "]").reconcile().block();

        IdentityProvider created = only("SSO Diametral");
        assertThat(created.getType()).isEqualTo("keycloak-oidc");
        assertThat(created.getClientId()).isEqualTo("graal-data");
        assertThat(created.getClientSecret()).isEqualTo(DeclaredIdentityProviders.PUBLIC_CLIENT_SECRET);
        assertThat(created.getMetadata().any()).containsEntry("discovery_url", DISCOVERY)
                .containsEntry("default_scope", "openid email profile").containsEntry(IdentityProviderTypes.AUTO_REDIRECT, true);
        verify(this.keycloak).createIdentityProvider(eq(this.diametral), any());
        verify(this.keycloak).redirectByDefault(this.diametral, created.getId());
        assertThat(this.linkedSeen).containsExactly(Set.of(created.getId()));
        assertThat(this.revokeSeen).containsExactly(true);
        assertThat(changes).singleElement().asString().contains("SSO Diametral").contains("créé");
    }

    @Test
    @DisplayName("conforme : un second passage n'écrit RIEN (ni Keycloak, ni base) et ne rend aucun changement")
    void secondPassWritesNothing() {
        DeclaredIdentityProviders reconciler = reconciler("[" + SSO + "]");
        reconciler.reconcile().block();
        int creates = this.store.creates;

        List<String> changes = reconciler.reconcile().block();

        assertThat(changes).isEmpty();
        assertThat(this.store.creates).isEqualTo(creates);
        assertThat(this.store.updates).isZero();
        verify(this.keycloak, times(1)).createIdentityProvider(any(), any());
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
        verify(this.keycloak, times(1)).redirectByDefault(any(), any());
        assertThat(this.store.of(this.diametral)).hasSize(1);
    }

    @Test
    @DisplayName("différent : la configuration déclarée est rapprochée (scope, URL, client) ; le secret et les autres clés restent")
    void driftIsReconciled() {
        reconciler("[" + SSO + "]").reconcile().block();
        IdentityProvider stored = this.store.of(this.diametral).values().iterator().next();
        stored.setClientSecret("un-secret-pose-a-la-main");
        stored.getMetadata().set("default_scope", "openid");
        stored.getMetadata().set("sync_mode", "FORCE");

        List<String> changes = reconciler("[" + SSO.replace("graal-data", "graal-data-2") + "]").reconcile().block();

        IdentityProvider after = only("SSO Diametral");
        assertThat(after.getClientId()).isEqualTo("graal-data-2");
        assertThat(after.getClientSecret()).as("le secret d'un fournisseur existant n'est jamais réécrit").isEqualTo("un-secret-pose-a-la-main");
        assertThat(after.getMetadata().any()).containsEntry("default_scope", "openid email profile").containsEntry("sync_mode", "FORCE");
        verify(this.keycloak).updateIdentityProvider(eq(this.diametral), any());
        assertThat(changes).singleElement().asString().contains("client_id").contains("default_scope");
        assertThat(this.store.updates).isEqualTo(1);
    }

    @Test
    @DisplayName("autoRedirect passé à false dans la liste : le renvoi d'office est retiré, le fournisseur n'est pas réécrit chez Keycloak")
    void redirectFollowsTheDeclaration() {
        reconciler("[" + SSO + "]").reconcile().block();
        reconciler("[" + SSO.replace("\"autoRedirect\": true", "\"autoRedirect\": false") + "]").reconcile().block();

        assertThat(IdentityProviderTypes.autoRedirect(only("SSO Diametral"))).isFalse();
        verify(this.keycloak).redirectByDefault(this.diametral, null);
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("jamais de suppression : l'Entra créé à la main reste intact, une entrée retirée de la liste laisse son fournisseur")
    void nothingIsEverDeleted() {
        this.store.of(this.diametral).put("entra", entra(false));
        reconciler("[" + SSO + "]").reconcile().block();
        reconciler("[]").reconcile().block();
        reconciler("[" + SSO.replace("SSO Diametral", "Autre SSO") + "]").reconcile().block();

        assertThat(this.store.of(this.diametral).values()).extracting(IdentityProvider::getName)
                .containsExactlyInAnyOrder("Microsoft Entra (Diametral)", "SSO Diametral", "Autre SSO");
        IdentityProvider untouched = this.store.of(this.diametral).get("entra");
        assertThat(untouched.getClientSecret()).isEqualTo("vrai-secret-entra");
        assertThat(untouched.getClientId()).isEqualTo("entra-app");
        assertThat(this.store.deletes).isZero();
        verify(this.keycloak, never()).deleteIdentityProvider(any(), any());
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("un AUTRE fournisseur renvoie déjà d'office : WARN, le déclaré est créé SANS renvoi, l'autre garde le sien")
    void oneRedirectPerTenantIsNotForced() {
        this.store.of(this.diametral).put("entra", entra(true));
        DeclaredIdentityProviders reconciler = reconciler("[" + SSO + "]");
        reconciler.reconcile().block();
        List<String> second = reconciler.reconcile().block();

        assertThat(IdentityProviderTypes.autoRedirect(only("SSO Diametral"))).isFalse();
        assertThat(IdentityProviderTypes.autoRedirect(this.store.of(this.diametral).get("entra"))).isTrue();
        verify(this.keycloak, never()).redirectByDefault(any(), any());
        assertThat(second).as("le réglage non forcé n'est pas un écart à rapprocher à chaque tour").isEmpty();
        assertThat(this.store.updates).isZero();
    }

    @Test
    @DisplayName("locataire introuvable : WARN, les autres locataires sont rapprochés ; locataire trouvé par son NOM")
    void missingTenantDoesNotStopTheOthers() {
        Tenant acme = tenant("8f0c-uuid", "acme");
        when(this.tenants.findTenants()).thenReturn(Flux.just(this.diametral, acme));
        String json = "[" + SSO.replace("\"diametral\"", "\"inconnu\"") + "," + SSO.replace("\"diametral\"", "\"acme\"") + "]";

        reconciler(json).reconcile().block();

        assertThat(this.store.of(acme).values()).extracting(IdentityProvider::getName).containsExactly("SSO Diametral");
        verify(this.keycloak).createIdentityProvider(eq(acme), any());
        verify(this.keycloak, times(1)).createIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("erreurs isolées : une entrée en échec n'empêche pas la suivante, et aucune liaison n'est retirée ce tour-là")
    void errorsAreIsolatedPerEntry() {
        doAnswer(call -> {
            IdentityProvider provider = call.getArgument(1);
            return "SSO Diametral".equals(provider.getName()) ? Mono.error(new IllegalStateException("Keycloak absent")) : Mono.just(provider);
        }).when(this.keycloak).createIdentityProvider(any(), any());
        String json = "[" + SSO + "," + SSO.replace("SSO Diametral", "Second").replace("\"autoRedirect\": true", "\"autoRedirect\": false") + "]";

        reconciler(json).reconcile().block();

        assertThat(this.store.of(this.diametral).values()).extracting(IdentityProvider::getName).containsExactly("Second");
        assertThat(this.revokeSeen).containsExactly(false);
    }

    @Test
    @DisplayName("un fournisseur existant de même nom mais d'un autre type n'est pas touché ; deux de même nom non plus")
    void ambiguousOrForeignProvidersAreLeftAlone() {
        IdentityProvider saml = new IdentityProvider();
        saml.setId("saml-1");
        saml.setType("saml");
        saml.setName("SSO Diametral");
        saml.setMetadata(new Metadata());
        this.store.of(this.diametral).put("saml-1", saml);

        reconciler("[" + SSO + "]").reconcile().block();

        assertThat(this.store.of(this.diametral)).hasSize(1);
        assertThat(this.store.updates + this.store.creates).isZero();
        assertThat(this.linkedSeen).containsExactly(Set.of());
    }

    @Test
    @DisplayName("hors leader, ou liste vide : rien n'est lu ni écrit")
    void onlyTheLeaderWorks() {
        LeaderElection follower = mock(LeaderElection.class);
        when(follower.isLeader()).thenReturn(false);
        assertThat(reconciler("[" + SSO + "]", follower).reconcile().block()).isEmpty();
        assertThat(reconciler("[]").reconcile().block()).isEmpty();
        verify(this.tenants, never()).findTenantById(anyString());
        verify(this.keycloak, never()).convergeEmailLinking(any(), any(), anyBoolean());
        assertThat(reconciler("[]").active()).isFalse();
    }
}
