package graal.systems.app.contract;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le contrat REST est stable (CLAUDE.md, regle 2) : une evolution est <strong>additive</strong>,
 * jamais une suppression. Ce test transforme cette regle en controle rejouable.
 *
 * <p>Les trois nombres viennent du S1, qui les avait mesures avant et apres la correction des 91
 * {@code style: simple} : <strong>198 chemins, 342 operations, 263 schemas</strong>. Le C7
 * (2026-09-28) y a ajoute {@code /data} et {@code /data?download} — quatre operations que
 * {@code DataHandler} servait sans que le contrat les declare : <strong>200 chemins, 346
 * operations</strong> ; le 2026-09-29, {@code POST /identities/{identityId}/secret}
 * ({@code rotateIdentitySecret}) : <strong>201 chemins, 347 operations</strong> ; le 2026-09-30,
 * {@code GET /audit/actions} ({@code findAuditActions}, R2.4) et ses trois schemas
 * ({@code AuditAction}, {@code AuditPrincipalType}, {@code AuditResult}) : <strong>202 chemins,
 * 348 operations, 266 schemas</strong> ; le 2026-10-01, {@code POST /datawarehouses/{datawarehouseId}/queries}
 * ({@code queryDataWarehouse}, ADR 0020 §5) et ses trois schemas : <strong>203 chemins, 349 operations,
 * 269 schemas</strong> ; le 2026-10-03, l'appartenance a un groupe ({@code findGroupMembers},
 * {@code addGroupMember}, {@code removeGroupMember}, dette 18) : <strong>205 chemins, 352 operations</strong> ; le 2026-10-03 encore, huit routes servies hors contrat y
 * entrent (dette 52 : PATCH de bridge, de groupe, de runtime, versions de runtime, changes d'entrepot, logs de stream) :
 * <strong>206 chemins, 360 operations</strong> ; le 2026-10-03 enfin, le reprovisionnement du stockage d'un locataire ({@code reprovisionTenantStorage}) : <strong>207 chemins, 361 operations</strong> ;
 * le 2026-10-06, le defi ALTCHA des tickets ({@code TicketChallenge}, #67) : <strong>210 chemins,
 * 364 operations, 270 schemas</strong> ; puis quatre schemas ({@code FollowedResource},
 * {@code LowCodeTemplateParameter}, {@code LowCodeTemplateMetadata}, {@code LowCodeVerifyReport},
 * {@code fix/contrat-social-lowcode}) : <strong>274 schemas</strong> ; le 2026-10-10 (lot L01, facturation), le
 * webhook Stripe ({@code stripeWebhook}), le reglement d'une transaction ({@code updateTransaction}) et trois
 * schemas ({@code PaymentProviderConfiguration}, {@code BankTransferCoordinates}, {@code PaymentSetup}) entrent,
 * et {@code POST /unused} ({@code weird}) SORT — la seule operation jamais retiree, par l'ADR 0035 : chemin
 * factice que le legacy n'avait ecrit que pour faire emettre le modele {@code Message} par son generateur,
 * jamais route. <strong>210 chemins, 365 operations, 277 schemas</strong> ; puis (vague 2, 2026-10-11, ADR 0038)
 * l'avoir ({@code cancelInvoice}) et le fichier SEPA ({@code createSepaDirectDebits}) : <strong>212 chemins,
 * 367 operations</strong>.
 * Une addition les
 * laisse identiques ou les augmente ; une disparition les
 * fait baisser, et c'est un bug.</p>
 *
 * <p>Les assertions qui suivent verifient en plus, une par une, les quatre arbitrages de contrat
 * du S3 — pour que la prochaine regeneration de {@code merged.yaml} ne les perde pas en silence.
 * Le pendant cote implementation est dans {@link ContractImplementationTest}.</p>
 */
class ContractStabilityTest {

    // 2026-10-10 (ADR 0053) : getMetricsForWorkspace et getMetricsForEndpoint, deux chemins ; lot L01 :
    // stripeWebhook et updateTransaction entrent, weird sort ; L01 vague 2 (ADR 0038) : cancelInvoice et
    // createSepaDirectDebits ; lot L09 : exportAuditActions, coûts par projet, rotation du coffre (ADR 0039).
    // L09 vague 2 (domaines, MFA), L05 (types d'instance), L06 (orchestration), L08 (contexte ai), L07
    // (connexions, lignage, qualité, aperçu), L12. Intégration integ/complet du 2026-10-14 : recompté sur
    // merged.yaml (276 chemins, 462 opérations, 354 schémas) ; HEAD d'intégration : 278, 464, 354. 2026-10-19
    // (chantier P2 « erreurs client ») : POST /client-errors (reportClientError) et son schéma
    // ClientErrorReport — 279, 465, 355. Couche de gouvernance du catalogue (2026-10-19, feat/catalogue-backend) :
    // synchronisation, snapshots, statistiques, aperçu, usages, facettes, glossaire (+9 chemins, +13 opérations,
    // +17 schémas) — 288, 478, 372. Recompté le 2026-10-23 sur merged.yaml : 297, 487, 389 ; infrastructure par
    // kubeconfig et namespace (feat/infra-kubeconfig-namespace) : POST /infrastructures/{id}/check
    // (checkInfrastructure) et ses deux schémas InfrastructureCheck, InfrastructureRightCheck — 298, 488, 391.
    // 2026-10-26 (ADR 0089, chantiers 4 et 5) : getSubscriptionUsage (GET /subscription-usage) et son schéma
    // SubscriptionUsage ; les champs du taux d'utilisation de ProjectCost — 299, 489, 392. 2026-10-27 (décision D6) :
    // le plafond d'un locataire par l'administrateur de la plateforme — findTenantQuotas, setTenantQuota,
    // deleteTenantQuota et le schéma QuotaLimit ; recompté sur merged.yaml : 301, 492, 394.
    // 2026-10-27 (ADR 0095) : le coffre externe du locataire, /secret-store (+3 chemins, +5 opérations, +7 schémas
    // SecretStore*), et la réponse 502 des opérations de /secrets — recompté au parseur après rebase sur main : 307, 500, 401.
    // 2026-10-30 : StreamPage (GET /streams déclarait un tableau, le serveur rend une page) — recompté : 309, 502, 402.
    // 2026-11-03 (ADR 0102) : décision d'une approbation, validation d'un workflow, dix schémas d'étape — 311, 504, 412.
    // 2026-11-04 (ADR 0102 §6) : révisions d'un workflow (liste, une révision) et WorkflowRevision — 313, 506, 413.
    // 2026-11-05 (ADR 0111) : mesures d'un run — getRunMeasures, getJobMeasureNames, getJobMeasureSeries et cinq
    // schémas RunMeasure* ; recompté au parseur sur merged.yaml : 319, 512, 437.
    // 2026-11-06 : les flux sortants des connexions (findConnectionEgressFlows, GET /connections/egress-flows) et ses
    // trois schémas ConnectionEgress* — recompté au parseur (PyYAML) sur merged.yaml : 321, 514, 444.
    // 2026-11-09 (ADR 0114, lot KG2b) : PATCH /kerberos/kdc, GET /kerberos/kdc/me/client-config, POST /kerberos/kdc/me/certificate
    // et quatre schémas (ManagedKdcUpdate, KerberosClientConfig, KerberosCertificateRequest, KerberosCertificate) — recompté au
    // parseur (PyYAML) sur merged.yaml : 328, 525, 452.
    // 2026-11-09 (ADR 0114, lot KG2c) : POST /kerberos/kdcproxy/{proxyId} (relais KKDCP, anonyme) et
    // POST /kerberos/kdc/principals/{principalId}/restore, sans schéma nommé — recompté au parseur (PyYAML) : 330, 527, 452.
    // 2026-11-10 (ADR 0113, suite 3) : POST /datawarehouses/{datawarehouseId}/rotate (rotateDataWarehouse), sans schéma —
    // recompté au parseur (PyYAML) sur merged.yaml : 334, 532, 456 (333, 531, 456 sur main avant ce lot).
    // 2026-11-14 (ADR 0120, lot 2) : les magasins gérés non SQL — /datastores (CRUD, start, stop, logs, inspect),
    // /datastore-engines et /tenants/{tenantId}/datastore-engines/{engine} (+9 chemins, +13 opérations) et douze schémas
    // DataStore* — recompté au parseur (PyYAML) sur merged.yaml : 343, 545, 468.
    // 2026-11-14 (ADR 0119) : POST /datawarehouses/{datawarehouseId}/promote et le schéma AdoptOptions — 344, 546, 470.
    // 2026-11-16 (ADR 0121) : le provisionnement SCIM d'un locataire — /scim/configuration (GET, PUT, DELETE),
    // /scim/configuration/token (POST) et le serveur SCIM /scim/v2/{tenantId}/{Users,Groups,ServiceProviderConfig,
    // ResourceTypes,Schemas} (15 opérations publiques), quatorze schémas Scim* — recompté au parseur (PyYAML) sur
    // merged.yaml : 354, 566, 484 (345, 547, 470 sur main avant ce lot).
    // 2026-11-25 (ADR 0114, lot K2, PR du contrat) : /kerberos/realms[/{realmId}] et
    // /projects/{projectId}/kerberos-identities[/{identityId}] (+4 chemins, +10 opérations, servies en 501
    // kerberos.realms / kerberos.identities jusqu'à la PR des ressources) et les schémas KerberosRealm, KerberosIdentity —
    // recompté au parseur (PyYAML) sur merged.yaml : 360, 579, 487 (356, 569, 485 sur main avant ce lot).
    private static final int PATHS = 360;
    private static final int OPERATIONS = 579;
    // 2026-11-14 (ADR 0118) : DbmateOptions (+1 schéma) — 343, 545, 469.
    // 2026-12-12 (ADR 0120) : le moteur ecphoria — EcphoriaDataStoreOptions, EcphoriaEmbedding, EcphoriaClientKey,
    // EcphoriaExternalClient (+4 schémas, aucun chemin) — recompté au parseur (PyYAML) sur merged.yaml : 360, 579, 492.
    private static final int SCHEMAS = 492;

    private static final Set<String> HTTP_METHODS =
            Set.of("get", "put", "post", "delete", "patch", "head", "options", "trace");

    private static final Map<String, Object> MERGED = load("merged.yaml");
    private static final Map<String, Object> COMMON = load("common-v100.yaml");

    @Test
    @DisplayName("le contrat n'a perdu ni chemin, ni operation, ni schema")
    void theContractHasLostNothing() {
        Map<String, Object> paths = section(MERGED, "paths");
        long operations = paths.values().stream()
                .filter(Map.class::isInstance)
                .flatMap(path -> ((Map<?, ?>) path).keySet().stream())
                .filter(key -> HTTP_METHODS.contains(String.valueOf(key)))
                .count();

        assertThat(paths).as("chemins de merged.yaml").hasSizeGreaterThanOrEqualTo(PATHS);
        assertThat(operations).as("operations de merged.yaml").isGreaterThanOrEqualTo(OPERATIONS);
        assertThat(schemas(MERGED)).as("schemas de merged.yaml").hasSizeGreaterThanOrEqualTo(SCHEMAS);
    }

    @Test
    @DisplayName("arbitrage 1 — Error porte un niveau champ (FieldError)")
    void errorCarriesAFieldLevel() {
        Map<String, Object> error = schema(COMMON, "Error");
        Map<String, Object> properties = section(error, "properties");

        assertThat(properties).containsKeys("code", "message", "reason", "hint", "errors");
        assertThat(section(properties, "errors")).containsEntry("type", "array");
        assertThat(section(section(properties, "errors"), "items"))
                .containsEntry("$ref", "#/components/schemas/FieldError");

        Map<String, Object> fieldError = schema(COMMON, "FieldError");
        assertThat(section(fieldError, "properties")).containsKeys("field", "code", "message");
    }

    @Test
    @DisplayName("arbitrage 2 — GET /projects rend bien un TABLEAU, comme le handler")
    void findProjectsReturnsAnArray() {
        Map<String, Object> get = section(section(section(MERGED, "paths"), "/projects"), "get");
        Map<String, Object> ok = section(section(get, "responses"), "200");
        Map<String, Object> media = section(section(ok, "content"), "application/vnd.graal.systems.v1.project+json");
        Map<String, Object> schema = section(media, "schema");

        // ProjectHandler#findProjects fait collectList().bodyValue(List<Project>) : un tableau nu.
        // Ce n'est donc PAS le contrat qui etait faux, c'est le mock MSW de la console, qui rend
        // une page Spring avec des parametres que le contrat ne declare meme pas.
        assertThat(schema).containsEntry("type", "array");
        assertThat(section(schema, "items")).containsEntry("$ref", "#/components/schemas/Project");
        assertThat(get).doesNotContainKey("parameters_page");
    }

    /**
     * 2026-10-30 — la seule correction NON additive d'une reponse, et pourquoi elle est permise.
     *
     * <p>{@code StreamHandler#findStreams} rend {@code Mono<Page<Stream>>} (via {@code PageUtils}, 20 par
     * defaut) depuis l'import du legacy : le serveur n'a JAMAIS emis le tableau nu que {@code merged.yaml}
     * declarait (le {@code system-v100.yaml} d'origine declarait deja {@code StreamPage}, perdu a la fusion).
     * Un client genere sur le tableau cassait des la premiere reponse — la console est tombee en prod le
     * 2026-10-30. Corriger la declaration ne change donc aucun octet servi ; c'est le contrat qui rejoint
     * le fil, comme pour les 18 autres listes paginees ({@code JobPage}, {@code BridgePage}…), avec leurs
     * {@code page}/{@code size}. La garde d'execution est {@code ListShapeContractTest}, qui compare la
     * forme REELLEMENT servie par chaque liste du contrat a sa declaration.</p>
     */
    @Test
    @DisplayName("GET /streams rend une StreamPage, comme le handler, et declare page et size (2026-10-30)")
    void findStreamsReturnsAPage() {
        Map<String, Object> get = section(section(section(MERGED, "paths"), "/streams"), "get");
        Map<String, Object> ok = section(section(get, "responses"), "200");
        Map<String, Object> media = section(section(ok, "content"), "application/vnd.graal.systems.v1.stream+json");

        assertThat(section(media, "schema")).containsEntry("$ref", "#/components/schemas/StreamPage");
        assertThat(((List<?>) get.get("parameters")).stream()
                .filter(Map.class::isInstance)
                .map(p -> String.valueOf(((Map<?, ?>) p).get("name")))
                .toList())
                .contains("page", "size");
        assertThat(schema(MERGED, "StreamPage").toString()).contains("common-v100.yaml#/components/schemas/Page", "#/components/schemas/Stream");
    }

    @Test
    @DisplayName("arbitrage 3 — Graph expose compatible_framework")
    void graphExposesCompatibleFramework() {
        Map<String, Object> properties = section(schema(MERGED, "Graph"), "properties");

        assertThat(properties).containsKey("compatible_framework");
        assertThat(section(properties, "compatible_framework")).containsEntry("type", "array");
        assertThat(section(section(properties, "compatible_framework"), "items")).containsEntry("type", "string");
        // Le stockage historique reste declare : l'addition ne remplace rien.
        assertThat(properties).containsKey("metadata");
    }

    @Test
    @DisplayName("arbitrage 4 — Notification1.vars est un objet, plus une chaine")
    void notificationVarsIsAnObject() {
        Map<String, Object> vars = section(section(schema(MERGED, "Notification1"), "properties"), "vars");

        assertThat(vars).containsEntry("type", "object");
        assertThat(vars).containsKey("additionalProperties");
    }

    @Test
    @DisplayName("findPermissions declare bien principal_type et principal_id en parametres de requete")
    void findPermissionsDeclaresItsPrincipal() {
        Map<String, Object> get = section(section(section(MERGED, "paths"), "/permissions"), "get");
        List<?> parameters = (List<?>) get.get("parameters");

        assertThat(parameters).isNotNull();
        assertThat(parameters.stream()
                .filter(Map.class::isInstance)
                .map(p -> String.valueOf(((Map<?, ?>) p).get("name")))
                .toList())
                .contains("resource_type", "resource_id", "principal_type", "principal_id");
    }

    /**
     * 2026-11-12 — la seconde correction NON additive d'un schéma de requête, et pourquoi elle est permise (ADR 0102 §7).
     *
     * <p>L'étape {@code agent} avait un troisième fournisseur, ajouté le 2026-11-04, qui déposait un ticket dans l'API
     * REST PRIVÉE d'un autre produit (son contrat recopié ici, un jeton de personne à portée totale dans la connexion).
     * Il n'a jamais été joué contre ce produit, aucun client ne l'utilise, et il contredisait la règle des deux produits
     * (ADR 0082 §2 : ils ne se parlent que par des protocoles publics). Il sort de l'énumération, avec les sept champs
     * qui n'existaient que pour lui. Ce que voit un client qui l'enverrait encore : 400 {@code WORKFLOW_INVALID} qui
     * nomme le fournisseur et ceux qui existent, à l'écriture comme au lancement — jamais un repli sur {@code llm}, ni
     * un 501 (rien n'est « éteint » : la valeur n'existe plus). Garde du reste : {@code AgentProvidersTest}.</p>
     */
    @Test
    @DisplayName("AgentTask.provider n'énumère plus que llm et a2a ; les champs du fournisseur retiré sont sortis (2026-11-12)")
    @SuppressWarnings("unchecked")
    void agentProvidersAreLlmAndA2aOnly() {
        java.util.List<Map<String, Object>> allOf = (java.util.List<Map<String, Object>>) schema(MERGED, "AgentTask").get("allOf");
        Map<String, Object> properties = section(allOf.get(1), "properties");

        assertThat((java.util.List<Object>) section(properties, "provider").get("enum")).containsExactly("llm", "a2a");
        assertThat(properties).containsKeys("prompt", "system", "model", "rag_index_id", "output_format", "temperature", "max_tokens",
                        "connection_id", "path", "poll_interval_seconds")
                .doesNotContainKeys("agent_project", "agent_workflow", "title", "fields", "labels", "budget_usd", "accept_outcomes");
    }

    // --- outillage -----------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String name) {
        try (InputStream in = ContractStabilityTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " absent du classpath (module protocol)");
            }
            return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        } catch (Exception e) {
            throw new IllegalStateException("Can not read " + name, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> parent, String key) {
        Object value = parent.get(key);
        assertThat(value).as("section %s", key).isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }

    @Test
    @DisplayName("aucun champ secret dans le contrat : ni cvc de carte, ni identifiants SMTP dans MailNotification (2026-10-02)")
    void noSecretFieldsInTheContract() {
        // MailNotification : allOf [Notification, {properties}] ; l'expéditeur et le serveur SMTP
        // viennent des métadonnées du locataire, jamais d'une requête.
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> allOf = (java.util.List<Map<String, Object>>) schema(MERGED, "MailNotification").get("allOf");
        Map<String, Object> mail = section(allOf.get(1), "properties");
        assertThat(mail).containsKeys("to", "subject").doesNotContainKeys("from", "username", "password", "host", "port");
        // PCI : un cvc n'est jamais demandé, ni gardé (CreditCardDetailsMixin l'ignore).
        assertThat(load("common-v100.yaml").toString()).doesNotContain("cvc");
        assertThat(MERGED.toString()).doesNotContain("cvc=");
    }

    private static Map<String, Object> schemas(Map<String, Object> document) {
        return section(section(document, "components"), "schemas");
    }

    private static Map<String, Object> schema(Map<String, Object> document, String name) {
        return section(schemas(document), name);
    }

    /** Les fichiers du protocole qui décrivent des opérations (common-v100.yaml n'en a aucune). */
    static final java.util.List<String> PROTOCOL = java.util.List.of("merged.yaml", "admin-code-v100.yaml", "billing-v100.yaml",
            "code-v100.yaml", "firewall-v100.yaml", "iam-v100.yaml", "internal-code-v100.yaml", "internal-timeline-v100.yaml",
            "meta-v100.yaml", "notification-v100.yaml", "quota-v100.yaml", "search-v100.yaml", "support-v100.yaml",
            "system-v100.yaml", "tenant-v100.yaml", "timeline-v100.yaml");

    @Test
    @DisplayName("toute opération déclare 503 DATABASE_BUSY et 504 DATABASE_TIMEOUT, avec Retry-After (2026-10-03)")
    @SuppressWarnings("unchecked")
    void everyOperationDeclaresDatabaseUnavailability() {
        // Toutes les opérations touchent la base, publiques comprises (POST /devices, POST /tickets,
        // recherche de realm) : graal-api rend 503/504 nommés quand elle ne sert pas à temps
        // (DatabaseUnavailable, lock_timeout, statement_timeout, pool).
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (String file : PROTOCOL) {
            Map<String, Object> paths = section(load(file), "paths");
            paths.forEach((path, item) -> ((Map<String, Object>) item).forEach((method, op) -> {
                if (op instanceof Map<?, ?> operation && operation.get("responses") instanceof Map<?, ?> responses) {
                    for (String code : new String[]{"503", "504"}) {
                        Object response = responses.containsKey(code) ? responses.get(code) : responses.get(Integer.valueOf(code));
                        if (!(response instanceof Map<?, ?> r) || !(r.get("headers") instanceof Map<?, ?> headers) || !headers.containsKey("Retry-After")) {
                            missing.add(file + " " + method + " " + path + " " + code);
                        }
                    }
                }
            }));
        }
        assertThat(missing).as("opérations sans 503/504 (avec Retry-After)").isEmpty();
    }

    /**
     * #484 (2026-10-30) a relevé que 18 listes paginées déclaraient {@code size} par défaut à 200 quand le serveur en sert
     * 20 ({@code PageUtils}, {@code SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE}, depuis le legacy). Arbitrage du
     * 2026-10-31 : c'est la DÉCLARATION qui rejoint le serveur, pas l'inverse. Aucun octet servi ne change ; passer le
     * serveur à 200 aurait décuplé sans prévenir la réponse de tout client qui omet {@code size} (les outils MCP, dont
     * la réponse part dans le contexte d'un modèle), alors qu'aucun client connu ne comptait sur 200 (le seul appelant
     * de la console sans {@code size}, {@code listGraphs}, lit désormais toutes les pages). Le défaut d'un paramètre est
     * documentaire ; un client généré ne l'envoie pas. {@code findTables} ignore {@code page}/{@code size} (toutes les
     * tables, un tableau) : il ne déclare plus de défaut de taille, et le dit. La garde d'exécution est
     * {@code ListShapeContractTest}, qui compare la {@code size} servie sans paramètre au défaut déclaré.
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("le défaut déclaré de size est celui que sert le serveur (20), dans chaque fichier du contrat (2026-10-31)")
    void declaredPageSizeDefaultIsTheServedOne() {
        String served = graal.systems.rest.SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE;
        java.util.List<String> wrong = new java.util.ArrayList<>();
        int checked = 0;
        for (String file : PROTOCOL) {
            Map<String, Object> contract = load(file);
            Map<String, Object> components = contract.get("components") instanceof Map<?, ?> c ? (Map<String, Object>) c : Map.of();
            Map<String, Object> shared = components.get("parameters") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
            for (Map.Entry<String, Object> path : section(contract, "paths").entrySet()) {
                for (Map.Entry<String, Object> method : ((Map<String, Object>) path.getValue()).entrySet()) {
                    if (!(method.getValue() instanceof Map<?, ?> op) || !(op.get("parameters") instanceof List<?> parameters)) {
                        continue;
                    }
                    for (Object parameter : parameters) {
                        Map<?, ?> param = (Map<?, ?>) parameter;
                        if (param.get("$ref") instanceof String ref && shared.get(ref.substring(ref.lastIndexOf('/') + 1)) instanceof Map<?, ?> resolved) {
                            param = resolved;
                        }
                        if (!"size".equals(param.get("name")) || !"query".equals(param.get("in")) || !(param.get("schema") instanceof Map<?, ?> schema)) {
                            continue;
                        }
                        checked++;
                        Object declared = schema.get("default");
                        if (declared != null && !served.equals(String.valueOf(declared))) {
                            wrong.add(file + " " + method.getKey() + " " + path.getKey() + " : " + declared);
                        }
                    }
                }
            }
        }
        assertThat(wrong).as("size déclaré par défaut à autre chose que %s", served).isEmpty();
        assertThat(checked).as("paramètres size relus").isGreaterThanOrEqualTo(20);

        Map<String, Object> tables = section(section(section(MERGED, "paths"), "/datawarehouses/{datawarehouseId}/tables"), "get");
        Map<?, ?> size = ((List<?>) tables.get("parameters")).stream()
                .map(p -> (Map<?, ?>) p)
                .filter(p -> "size".equals(p.get("name")))
                .findFirst().orElseThrow();
        assertThat(String.valueOf(size.get("description"))).startsWith("Ignored");
        assertThat(((Map<?, ?>) size.get("schema")).containsKey("default")).isFalse();
    }
}
