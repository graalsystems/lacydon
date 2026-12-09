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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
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
 * Le pendant de {@link WritesRequireAPermissionTest} pour les LECTURES (2026-10-05). Chaque {@code GET} du contrat
 * est appelé par carole — une utilisatrice du locataire SANS aucune affectation —, sur de vraies lignes
 * ({@link RealResources}) ; elle doit recevoir 403, 404 (anti-oracle) ou 501. Mesuré sur main : elle lisait les
 * moyens de paiement et les factures du locataire, ses règles de pare-feu, les tickets des autres. Les lectures
 * ouvertes VOULUES (son propre profil, le catalogue des runtimes…) sont dans {@code rbac/lectures-sans-droit.tsv},
 * commentées, liste qui ne peut que baisser.
 */
class ReadsRequireAPermissionTest extends FullContextTest {

    static final String INVENTORY = "rbac/lectures-sans-droit.tsv";

    private org.springframework.test.web.reactive.server.WebTestClient large;

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        // carole est SANS affectation par définition : une affectation ou une appartenance à un groupe laissée par un
        // autre test de la même JVM (DataConnectionContextTest la faisait propriétaire d'un projet) la ferait lire ce
        // projet, et le balayage y verrait une fuite selon l'ordre des classes — rouge en CI, vert seul (2026-11-05).
        FullContext.sql("delete from s_iam.role_assignment where principal_id = 'c7-user-c'",
                "delete from s_iam.group_member where user_id = 'c7-user-c'");
        RealResources.reseed();
        this.large = this.client.mutate().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purge();
    }

    record Read(String path, String accept) {
        String key() {
            return "GET " + this.path;
        }
    }

    @SuppressWarnings("unchecked")
    static List<Read> reads() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = ReadsRequireAPermissionTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        List<Read> reads = new ArrayList<>();
        ((Map<String, Object>) merged.get("paths")).forEach((path, item) -> {
            if (!(((Map<String, Object>) item).get("get") instanceof Map<?, ?> op)) {
                return;
            }
            String accept = "application/json";
            if (op.get("responses") instanceof Map<?, ?> responses) {
                for (Map.Entry<?, ?> e : responses.entrySet()) {
                    if (String.valueOf(e.getKey()).startsWith("2") && e.getValue() instanceof Map<?, ?> r
                            && r.get("content") instanceof Map<?, ?> c && !c.isEmpty()) {
                        accept = String.valueOf(c.keySet().iterator().next());
                        break;
                    }
                }
            }
            reads.add(new Read(path, accept));
        });
        return reads;
    }

    /** Les identifiants de ressources du locataire A (fixtures) présents dans la réponse ; les siens exclus. */
    static List<String> leaks(String body) {
        java.util.TreeSet<String> found = new java.util.TreeSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b(bal-[a-z-]+|c7-[a-z0-9-]+)").matcher(body);
        while (m.find()) {
            String id = m.group(1);
            if (!id.equals("c7-user-c") && !id.equals(FullContext.TENANT_A) && !id.startsWith("c7-realm")) {
                found.add(id);
            }
        }
        return new ArrayList<>(found);
    }

    @Test
    @DisplayName("une utilisatrice sans affectation ne lit rien du locataire hors des lectures ouvertes voulues")
    void noReadWithoutAPermission() throws Exception {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (Read read : reads()) {
            String uri = WritesRequireAPermissionTest.concrete(read.path());
            String accept = read.accept().replace("*/*", "application/json");
            // 16 Mio : `GET /docs/openapi.json` (D3, 2026-10-27) rend le contrat entier (≈ 1,3 Mo), au-delà des
            // 256 Kio du client de test par défaut ; sa lecture sans affectation est VOULUE et ne fuit rien du locataire.
            EntityExchangeResult<String> r = this.large.get().uri(uri)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                    .accept(MediaType.parseMediaType(accept))
                    .exchange().expectBody(String.class).returnResult();
            int status = r.getStatus().value();
            String body = r.getResponseBody() == null ? "" : r.getResponseBody();
            // Une liste FILTRÉE (200, vide) ne fuit rien : la fuite, c'est une ressource du locataire dans la réponse.
            List<String> leaked = leaks(body);
            report.add(read.key() + "\t" + status + "\t" + String.join(",", leaked));
            // La clé de l'inventaire est le statut et la PRÉSENCE d'une fuite, pas la liste des identifiants : les
            // lignes laissées par d'autres tests de la même JVM la font varier (mesuré le 2026-10-05).
            if (status / 100 == 2 && !leaked.isEmpty()) {
                observed.put(read.key(), status + " fuite");
            } else if (status >= 500 && status != 501 && status != 503 && status != 504) {
                observed.put(read.key(), String.valueOf(status));
            }
        }
        Files.writeString(Path.of("target/rbac-lectures.tsv"), String.join("\n", report) + "\n");

        Map<String, String> expected = new LinkedHashMap<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(INVENTORY)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    String[] f = line.split("\t");
                    expected.put(f[0], f[1]);
                }
            }
        }
        List<String> news = new ArrayList<>();
        observed.forEach((k, v) -> {
            if (!v.equals(expected.get(k))) {
                news.add(k + " → " + v);
            }
        });
        List<String> gone = new ArrayList<>();
        expected.forEach((k, v) -> {
            if (!v.equals(observed.get(k))) {
                gone.add(k + " (attendu " + v + ", observé " + observed.getOrDefault(k, "403/404/501") + ")");
            }
        });
        assertThat(report).as("lectures appelées").hasSizeGreaterThan(100);
        assertThat(news).as("lectures d'une utilisatrice sans affectation, absentes de " + INVENTORY).isEmpty();
        assertThat(gone).as("lignes de " + INVENTORY + " qui ne se constatent plus : les retirer").isEmpty();
    }

    /** Le pendant positif : la facturation, le pare-feu et les tickets restent lisibles par le Tenant Administrator. */
    @Test
    @DisplayName("le Tenant Administrator lit toujours les moyens de paiement, factures, règles de pare-feu et tickets")
    void theTenantAdministratorStillReads() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        Map<String, String> expected = Map.of(
                "/api/v1/paymentmethods", "bal-payment",
                "/api/v1/invoices", "bal-invoice",
                "/api/v1/firewall/rules", "bal-rule",
                "/api/v1/tickets", "bal-ticket",
                "/api/v1/subscriptions", "bal-subscription");
        List<String> failures = new ArrayList<>();
        expected.forEach((uri, id) -> {
            EntityExchangeResult<String> r = this.client.get().uri(uri)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice)
                    .accept(MediaType.APPLICATION_JSON, MediaType.ALL)
                    .exchange().expectBody(String.class).returnResult();
            String body = r.getResponseBody() == null ? "" : r.getResponseBody();
            if (r.getStatus().value() / 100 != 2 || !body.contains(id)) {
                failures.add(uri + " → " + r.getStatus().value());
            }
        });
        // le téléchargement d'une facture lui est ouvert ; une facture sans document voit son PDF rendu à la
        // demande depuis le 2026-10-10 (L01, ADR 0037) : 200 (c'était 501 tant que la génération était coupée)
        int download = this.client.get().uri("/api/v1/invoices/bal-invoice?download")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
        if (download != 200) {
            failures.add("/api/v1/invoices/bal-invoice?download → " + download);
        }
        // et l'audit du locataire (le harnais n'a pas de Keycloak : liste vide, pas d'erreur)
        int audit = this.client.get().uri("/api/v1/auditlogs")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
        if (audit != 200) {
            failures.add("/api/v1/auditlogs → " + audit);
        }
        assertThat(failures).as("lectures du Tenant Administrator refusées").isEmpty();
    }
}
