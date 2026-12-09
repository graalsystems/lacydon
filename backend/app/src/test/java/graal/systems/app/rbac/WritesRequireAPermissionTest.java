package graal.systems.app.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le filet des écritures (2026-10-03) : TOUTE opération d'écriture du contrat (POST, PUT, PATCH, DELETE),
 * appelée par un utilisateur du locataire SANS aucune affectation, doit rendre 403 (refus de droit) ou
 * 404 (anti-oracle) — jamais 2xx (une écriture que rien ne gardait), jamais 500.
 *
 * <p>Il aurait attrapé d'un coup les cinq trous trouvés un par un le 2026-10-03 (groupes, utilisateurs,
 * identités, applications, catalogue des runtimes). Les identifiants de chemin désignent des ressources
 * RÉELLES du harnais quand il en a (un 404 sur un identifiant inventé ne prouve rien), sinon un UUID.</p>
 *
 * <p>Les exceptions voulues sont figées dans {@code rbac/ecritures-sans-droit.tsv}, une par ligne,
 * commentée ; la liste ne peut que baisser.</p>
 */
class WritesRequireAPermissionTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    /** Les identifiants réels du harnais, par nom de paramètre de chemin. */
    static final Map<String, String> REAL = Map.ofEntries(
            Map.entry("tenantId", TENANT_A),
            Map.entry("projectId", "c7-projet-a"), Map.entry("project_id", "c7-projet-a"),
            Map.entry("userId", "c7-user-a"), Map.entry("user_id", "c7-user-a"),
            Map.entry("identityId", FullContext.IDENTITY_A));

    /**
     * Un corps plausible pour toute création : les champs que les écritures exigent le plus souvent.
     * Jackson 3 ignore les champs inconnus : chaque opération y prend ce qu'elle lit. Sans lui, la
     * plupart des créations échouaient en validation (ou en 500 sur un {@code bind(nom, null)} évalué
     * avant le contrôle de droit), et le balayage ne prouvait rien.
     */
    static final String PLAUSIBLE = """
            {"name":"balayage","description":"balayage","title":"balayage","subject":"balayage","content":"balayage",
             "email":"balayage@graal.test","username":"balayage","password":"balayage-1234","scope":"user","type":"user",
             "term":"balayage","provider":"stripe","product_reference":"balayage",
             "resource_type":"project","resource_id":"c7-projet-a","role_id":"0000-0000-0000-0001",
             "principal_type":"user","principal_id":"c7-user-c","labels":{},"metadata":{},"requests":[]}""";

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        List<String> errors = RealResources.seed();
        if (!errors.isEmpty()) {
            System.out.println("BALAYAGE-FIXTURE " + errors);
        }
    }

    @AfterAll
    static void purge() throws Exception {
        assertThat(RealResources.purge()).as("lignes du balayage non retirées").isEmpty();
    }

    record Operation(String method, String path, String contentType, String accept, boolean hasBody) {
        String key() {
            return this.method + " " + this.path;
        }
    }

    @SuppressWarnings("unchecked")
    static List<Operation> writes() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = WritesRequireAPermissionTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        List<Operation> ops = new ArrayList<>();
        ((Map<String, Object>) merged.get("paths")).forEach((path, item) -> ((Map<String, Object>) item).forEach((method, raw) -> {
            if (!List.of("post", "put", "patch", "delete").contains(method) || !(raw instanceof Map<?, ?> op)) {
                return;
            }
            String contentType = null;
            if (op.get("requestBody") instanceof Map<?, ?> body && body.get("content") instanceof Map<?, ?> content && !content.isEmpty()) {
                contentType = String.valueOf(content.keySet().iterator().next());
            }
            String accept = "*/*";
            if (op.get("responses") instanceof Map<?, ?> responses) {
                for (Map.Entry<?, ?> e : responses.entrySet()) {
                    String code = String.valueOf(e.getKey());
                    if (code.startsWith("2") && e.getValue() instanceof Map<?, ?> r && r.get("content") instanceof Map<?, ?> c && !c.isEmpty()) {
                        accept = String.valueOf(c.keySet().iterator().next());
                        break;
                    }
                }
            }
            ops.add(new Operation(method.toUpperCase(), path, contentType, accept, contentType != null));
        }));
        return ops;
    }

    static String concrete(String path) {
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^}]+)}").matcher(path);
        while (m.find()) {
            String param = m.group(1);
            String id = REAL.containsKey(param) ? REAL.get(param)
                    : RealResources.TARGETS.containsKey(param) ? RealResources.TARGETS.get(param).id()
                    : "00000000-0000-4000-8000-0000000000aa";
            m.appendReplacement(out, id);
        }
        m.appendTail(out);
        return "/api/v1" + out;
    }

    record Reply(int status, String code) {
    }

    private int call(Operation op, String token) {
        return reply(op, token).status();
    }

    private Reply reply(Operation op, String token) {
        WebTestClient.RequestBodySpec spec = this.client.method(HttpMethod.valueOf(op.method())).uri(concrete(op.path()))
                .header("X-Tenant", TENANT_A)
                .header("Authorization", "Bearer " + token)
                .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")));
        EntityExchangeResult<String> result;
        if (op.hasBody()) {
            String type = op.contentType();
            String body = "PATCH".equals(op.method()) ? "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"balayage\"}]" : PLAUSIBLE;
            if (type.startsWith("multipart/")) {
                org.springframework.http.client.MultipartBodyBuilder multipart = new org.springframework.http.client.MultipartBodyBuilder();
                multipart.part("file", "x".getBytes(StandardCharsets.UTF_8)).filename("x.txt").contentType(MediaType.TEXT_PLAIN);
                result = spec.contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(org.springframework.web.reactive.function.BodyInserters.fromMultipartData(multipart.build()))
                        .exchange().expectBody(String.class).returnResult();
            } else {
                result = spec.contentType(MediaType.parseMediaType(type)).bodyValue(body).exchange().expectBody(String.class).returnResult();
            }
        } else {
            result = spec.exchange().expectBody(String.class).returnResult();
        }
        String body = result.getResponseBody() == null ? "" : result.getResponseBody();
        java.util.regex.Matcher code = java.util.regex.Pattern.compile("\"code\"\\s*:\\s*\"([A-Z_a-z.\\-/]+)\"").matcher(body);
        return new Reply(result.getStatus().value(), code.find() ? code.group(1) : "");
    }

    /**
     * Le pendant positif des contrôles « Tenant Administrator » posés par ce balayage (règles de
     * pare-feu, moyens de paiement, tickets) : sans lui, le garde ci-dessous serait vert sur une
     * fonction fermée à tous.
     */
    static final List<String> TENANT_ADMIN_WRITES = List.of(
            "PATCH /firewall/rules/{ruleId}", "PATCH /tickets/{ticketId}", "PATCH /paymentmethods/{paymentMethodId}",
            "DELETE /firewall/rules/{ruleId}", "DELETE /tickets/{ticketId}", "DELETE /paymentmethods/{paymentMethodId}");

    @Test
    @DisplayName("le Tenant Administrator écrit toujours là où le balayage a fermé (règles, moyens de paiement, tickets)")
    void theTenantAdministratorStillWrites() throws Exception {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        Map<String, Operation> byKey = new java.util.HashMap<>();
        writes().forEach(op -> byKey.put(op.key(), op));
        List<String> failures = new ArrayList<>();
        try {
            for (String key : TENANT_ADMIN_WRITES) {
                Operation op = byKey.get(key);
                if (op == null) {
                    failures.add(key + " : absente du contrat");
                    continue;
                }
                Reply reply = reply(op, alice);
                if (reply.status() / 100 != 2) {
                    failures.add(key + " → " + reply.status() + " " + reply.code());
                }
            }
        } finally {
            RealResources.reseed();
        }
        assertThat(failures).as("écritures du Tenant Administrator refusées").isEmpty();
    }

    @Test
    @DisplayName("aucune écriture n'aboutit pour un utilisateur sans affectation : 403, 404 ou 501, sauf les exceptions inventoriées")
    void noWriteSucceedsWithoutAPermission() throws Exception {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        Map<String, Integer> expected = new LinkedHashMap<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("rbac/ecritures-sans-droit.tsv")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    String[] cells = line.split("\t");
                    expected.put(cells[0].trim(), Integer.valueOf(cells[1].trim()));
                }
            }
        }
        // Les suppressions en dernier : sinon un PATCH vise une ressource déjà supprimée (404, rien prouvé).
        List<Operation> ordered = new ArrayList<>(writes());
        ordered.sort(java.util.Comparator.comparing((Operation op) -> "DELETE".equals(op.method())));
        List<String> violations = new ArrayList<>();
        StringBuilder report = new StringBuilder();
        for (Operation op : ordered) {
            Reply r = reply(op, carole);
            report.append(r.status()).append('\t').append(op.key()).append('\t').append(r.code()).append('\n');
            Integer exception = expected.remove(op.key());
            if (exception != null) {
                if (exception != r.status()) {
                    violations.add(op.key() + " : inventorié à " + exception + ", rend " + r.status() + " " + r.code() + " — mettre l'inventaire à jour (il ne peut que baisser)");
                }
            } else if (r.status() != 403 && r.status() != 404 && r.status() != 501) {
                violations.add(op.key() + " : " + r.status() + " " + r.code());
            }
        }
        Files.writeString(Path.of("target/rbac-ecritures.tsv"), report.toString());
        assertThat(expected.keySet()).as("lignes de l'inventaire sans opération au contrat").isEmpty();
        assertThat(violations).as("écritures d'un utilisateur sans affectation (voir target/rbac-ecritures.tsv)").isEmpty();
    }
}
