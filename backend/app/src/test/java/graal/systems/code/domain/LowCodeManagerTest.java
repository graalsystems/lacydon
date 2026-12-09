package graal.systems.code.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeTemplate;
import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.TemplateCatalogAdapter;
import graal.systems.core.Blob;
import graal.systems.core.InternalException;
import graal.systems.core.StringBlob;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La galerie de gabarits et les actions sur un DAG, sans Spring (2026-10-06) : le rendu dans l'ARBRE
 * (pas de réécriture du JSON par une valeur), la validation des valeurs, l'ordre des versions, et le
 * droit vérifié AVANT tout appel au moteur.
 */
class LowCodeManagerTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String READ = "/lowcode/read";
    static final String EXECUTE = "/lowcode/execute";

    RbacService rbac;
    TemplateCatalogAdapter catalog;
    InterpreterAdapter interpreter;
    LowCodeManager manager;
    Tenant tenant;

    static LowCodeTemplate template(String name, String version) {
        return new LowCodeTemplate(name, version, "d", List.of(
                new LowCodeTemplate.Parameter("bucket", "string", "b", null),
                new LowCodeTemplate.Parameter("structure", "array", "s", null),
                new LowCodeTemplate.Parameter("limit", "integer", "l", null)),
                JSON.readTree("""
                        {"id":"x","tasks":[{"id":"r","type":"read","params":{
                          "bucket":"{{ bucket }}","path":"s3://{{bucket}}/in/{{ limit }}","structure":"{{ structure }}",
                          "n":"{{limit}}","fixed":"${AWS_ACCESS_KEY_ID}","{{ bucket }}":"clé jamais réécrite"}}]}"""));
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.rbac = Mockito.mock(RbacService.class);
        this.catalog = Mockito.mock(TemplateCatalogAdapter.class);
        this.interpreter = Mockito.mock(InterpreterAdapter.class);
        this.tenant = new Tenant();
        this.tenant.setId("t");
        this.manager = new LowCodeManager(this.rbac, this.catalog, List.of(this.interpreter));
        Mockito.when(this.catalog.findTemplates()).thenReturn(Flux.just(
                template("b", "1.9.0"), template("a", "1.0.0"), template("b", "1.10.0"), template("b", "1.2.0")));
        Mockito.when(this.interpreter.isSupported(ArgumentMatchers.any(), ArgumentMatchers.eq("etl"), ArgumentMatchers.anyString())).thenReturn(true);
    }

    @SuppressWarnings("unchecked")
    void grant(String... permissions) {
        for (String permission : permissions) {
            Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.eq("tenant"), ArgumentMatchers.eq("t"),
                    ArgumentMatchers.eq(permission), ArgumentMatchers.any(Mono.class))).thenAnswer(i -> i.getArgument(4));
            Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.eq("tenant"), ArgumentMatchers.eq("t"),
                    ArgumentMatchers.eq(permission), ArgumentMatchers.any(Flux.class))).thenAnswer(i -> i.getArgument(4));
        }
    }

    @SuppressWarnings("unchecked")
    void deny(String permission) {
        InternalException refused = graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException(permission);
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.eq("tenant"), ArgumentMatchers.eq("t"),
                ArgumentMatchers.eq(permission), ArgumentMatchers.any(Mono.class))).thenReturn(Mono.error(refused));
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.eq("tenant"), ArgumentMatchers.eq("t"),
                ArgumentMatchers.eq(permission), ArgumentMatchers.any(Flux.class))).thenReturn(Flux.error(refused));
    }

    @Test
    @DisplayName("la galerie rend la DERNIÈRE version de chaque gabarit, et les versions en ordre numérique")
    void latestAndNumericOrder() {
        grant(READ);
        assertThat(this.manager.findTemplates(this.tenant).map(t -> t.name() + "@" + t.version()).collectList().block())
                .containsExactly("a@1.0.0", "b@1.10.0");
        assertThat(this.manager.findTemplateVersions(this.tenant, "b").collectList().block())
                .containsExactly("1.2.0", "1.9.0", "1.10.0");
        assertThat(this.manager.findTemplateVersions(this.tenant, "inconnu").collectList().block()).isEmpty();
        assertThat(this.manager.findTemplate(this.tenant, "b", "1.9.0").block()).isNotNull();
        assertThat(this.manager.findTemplate(this.tenant, "b", "9.9.9").block()).isNull();
    }

    @Test
    @DisplayName("rendu : valeur typée à la place d'un emplacement entier, texte au milieu d'un texte, clés intactes")
    void renderInTheTree() {
        grant(EXECUTE);
        JsonNode values = JSON.readTree("""
                {"bucket":"b\\",\\"evil\\":\\"x","structure":[{"name":"c","type":"str"}],"limit":3}""");
        JsonNode dag = this.manager.renderTemplate(this.tenant, "a", "1.0.0", values).block();
        JsonNode params = dag.path("tasks").get(0).path("params");
        // La valeur garde ses guillemets DANS la chaîne : aucune clé « evil » n'apparaît.
        assertThat(params.path("bucket").stringValue()).isEqualTo("b\",\"evil\":\"x");
        assertThat(params.has("evil")).isFalse();
        assertThat(params.path("structure").isArray()).isTrue();
        assertThat(params.path("structure").get(0).path("name").stringValue()).isEqualTo("c");
        assertThat(params.path("n").isIntegralNumber()).isTrue();
        assertThat(params.path("n").asInt()).isEqualTo(3);
        assertThat(params.path("path").stringValue()).isEqualTo("s3://b\",\"evil\":\"x/in/3");
        assertThat(params.path("fixed").stringValue()).isEqualTo("${AWS_ACCESS_KEY_ID}");
        assertThat(params.has("{{ bucket }}")).isTrue();
        assertThat(dag.toString()).doesNotContain("{{ structure }}");
    }

    @Test
    @DisplayName("rendu : valeur manquante, inconnue ou mal typée, corps qui n'est pas un objet → 400 TEMPLATE_INVALID_VALUES")
    void renderRefusesBadValues() {
        grant(EXECUTE);
        for (String body : List.of(
                "{\"bucket\":\"b\",\"structure\":[]}",
                "{\"bucket\":\"b\",\"structure\":[],\"limit\":1,\"autre\":1}",
                "{\"bucket\":1,\"structure\":[],\"limit\":1}",
                "{\"bucket\":\"b\",\"structure\":\"pas un tableau\",\"limit\":1}",
                "{\"bucket\":\"b\",\"structure\":[],\"limit\":1.5}",
                "[1,2]")) {
            assertThatThrownBy(() -> this.manager.renderTemplate(this.tenant, "a", "1.0.0", JSON.readTree(body)).block())
                    .as(body)
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("TEMPLATE_INVALID_VALUES"));
        }
    }

    @Test
    @DisplayName("sans /lowcode/read ni /lowcode/execute : refus, et le moteur n'est jamais appelé")
    void refusedBeforeAnything() {
        deny(READ);
        deny(EXECUTE);
        assertThatThrownBy(() -> this.manager.findTemplates(this.tenant).collectList().block()).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> this.manager.findTaskActions(this.tenant).collectList().block()).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> this.manager.renderTemplate(this.tenant, "a", "1.0.0", JSON.readTree("{}")).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("UNAUTHORIZED"));
        assertThatThrownBy(() -> this.manager.applyTask(this.tenant, JSON.readTree("{\"type\":\"user\"}")).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("UNAUTHORIZED"));
        Mockito.verifyNoInteractions(this.interpreter);
    }

    @Test
    @DisplayName("actions : verify rend le rapport du moteur, code son archive ; une entrée invalide n'atteint pas le moteur")
    void applyTask() {
        grant(READ, EXECUTE);
        assertThat(this.manager.findTaskActions(this.tenant).map(a -> a.type()).collectList().block()).containsExactly("code", "verify");

        Mockito.when(this.interpreter.check(ArgumentMatchers.anyString(), ArgumentMatchers.eq("etl"), ArgumentMatchers.eq("pandas")))
                .thenReturn(Mono.just("[{\"r\":[]},[\"pandas\"]]"));
        Blob report = this.manager.applyTask(this.tenant, JSON.readTree("{\"type\":\"verify\",\"language\":\"pandas\",\"dag\":{\"id\":\"x\",\"tasks\":[]}}")).block();
        assertThat(new String(report.toBytes().block())).isEqualTo("[{\"r\":[]},[\"pandas\"]]");
        assertThat(report.getMetadata().getContentType().toString()).isEqualTo("application/json");

        Blob zip = new StringBlob(new graal.systems.core.BlobMetadata(), "PK");
        Mockito.when(this.interpreter.isValid(ArgumentMatchers.anyString(), ArgumentMatchers.eq("etl"), ArgumentMatchers.eq("pyspark"))).thenReturn(Mono.just(true));
        Mockito.when(this.interpreter.translate(ArgumentMatchers.anyString(), ArgumentMatchers.eq("etl"), ArgumentMatchers.eq("pyspark"))).thenReturn(Mono.just(zip));
        assertThat(this.manager.applyTask(this.tenant, JSON.readTree("{\"type\":\"code\",\"language\":\"pyspark\",\"dag\":{\"id\":\"x\",\"tasks\":[]}}")).block())
                .isSameAs(zip);

        for (String body : List.of(
                "{\"type\":\"user\",\"language\":\"pandas\",\"dag\":{}}",
                "{\"type\":\"code\",\"language\":\"ray\",\"dag\":{}}",
                "{\"type\":\"code\",\"language\":\"pandas\"}",
                "\"code\"")) {
            assertThatThrownBy(() -> this.manager.applyTask(this.tenant, JSON.readTree(body)).block()).as(body).isInstanceOf(InternalException.class);
        }
        Mockito.verify(this.interpreter, Mockito.times(1)).check(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
        Mockito.verify(this.interpreter, Mockito.times(1)).translate(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("chaque gabarit LIVRÉ se rend avec ses exemples : plus aucun emplacement, S3 par références seulement")
    void shippedTemplatesRender() {
        for (LowCodeTemplate template : new graal.systems.code.etl.EtlTemplateCatalog().findTemplates().collectList().block()) {
            tools.jackson.databind.node.ObjectNode values = JSON.createObjectNode();
            template.parameters().forEach(p -> values.set(p.name(), p.example()));
            String dag = LowCodeManager.render(template, values).toString();
            assertThat(dag).as(template.name()).doesNotContain("{{");
            // Les clés et l'endpoint d'un bucket ne viennent jamais du DAG (LowCodeCredentials).
            assertThat(dag).contains("\"access_key\":\"${AWS_ACCESS_KEY_ID}\"", "\"secret_key\":\"${AWS_SECRET_ACCESS_KEY}\"",
                    "\"endpoint\":\"${AWS_ENDPOINT_URL}\"");
        }
    }

    @Test
    @DisplayName("ordre des versions : numérique segment par segment")
    void versions() {
        assertThat(List.of("1.10.0", "1.2", "1.9.0", "0.1", "1.2.1").stream().sorted(LowCodeManager.VERSIONS).toList())
                .containsExactly("0.1", "1.2", "1.2.1", "1.9.0", "1.10.0");
    }
}
