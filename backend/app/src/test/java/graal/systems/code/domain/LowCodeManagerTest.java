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
 * The template gallery and the actions on a DAG, without Spring (2026-10-06): rendering in the TREE
 * (no rewriting of the JSON by a value), value validation, version ordering, and the
 * permission checked BEFORE any call to the engine.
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
                          "n":"{{limit}}","fixed":"${AWS_ACCESS_KEY_ID}","{{ bucket }}":"key never rewritten"}}]}"""));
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
    @DisplayName("the gallery returns the LATEST version of each template, and the versions in numeric order")
    void latestAndNumericOrder() {
        grant(READ);
        assertThat(this.manager.findTemplates(this.tenant).map(t -> t.name() + "@" + t.version()).collectList().block())
                .containsExactly("a@1.0.0", "b@1.10.0");
        assertThat(this.manager.findTemplateVersions(this.tenant, "b").collectList().block())
                .containsExactly("1.2.0", "1.9.0", "1.10.0");
        assertThat(this.manager.findTemplateVersions(this.tenant, "unknown").collectList().block()).isEmpty();
        assertThat(this.manager.findTemplate(this.tenant, "b", "1.9.0").block()).isNotNull();
        assertThat(this.manager.findTemplate(this.tenant, "b", "9.9.9").block()).isNull();
    }

    @Test
    @DisplayName("rendering: typed value in place of a whole placeholder, text in the middle of a text, keys intact")
    void renderInTheTree() {
        grant(EXECUTE);
        JsonNode values = JSON.readTree("""
                {"bucket":"b\\",\\"evil\\":\\"x","structure":[{"name":"c","type":"str"}],"limit":3}""");
        JsonNode dag = this.manager.renderTemplate(this.tenant, "a", "1.0.0", values).block();
        JsonNode params = dag.path("tasks").get(0).path("params");
        // The value keeps its quotes INSIDE the string: no "evil" key appears.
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
    @DisplayName("rendering: missing, unknown or mistyped value, body that is not an object → 400 TEMPLATE_INVALID_VALUES")
    void renderRefusesBadValues() {
        grant(EXECUTE);
        for (String body : List.of(
                "{\"bucket\":\"b\",\"structure\":[]}",
                "{\"bucket\":\"b\",\"structure\":[],\"limit\":1,\"other\":1}",
                "{\"bucket\":1,\"structure\":[],\"limit\":1}",
                "{\"bucket\":\"b\",\"structure\":\"not an array\",\"limit\":1}",
                "{\"bucket\":\"b\",\"structure\":[],\"limit\":1.5}",
                "[1,2]")) {
            assertThatThrownBy(() -> this.manager.renderTemplate(this.tenant, "a", "1.0.0", JSON.readTree(body)).block())
                    .as(body)
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("TEMPLATE_INVALID_VALUES"));
        }
    }

    @Test
    @DisplayName("without /lowcode/read or /lowcode/execute: refusal, and the engine is never called")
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
    @DisplayName("actions: verify returns the engine report, code its archive; an invalid input does not reach the engine")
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
    @DisplayName("each SHIPPED template renders with its examples: no placeholder left, S3 by references only")
    void shippedTemplatesRender() {
        for (LowCodeTemplate template : new graal.systems.code.etl.EtlTemplateCatalog().findTemplates().collectList().block()) {
            tools.jackson.databind.node.ObjectNode values = JSON.createObjectNode();
            template.parameters().forEach(p -> values.set(p.name(), p.example()));
            String dag = LowCodeManager.render(template, values).toString();
            assertThat(dag).as(template.name()).doesNotContain("{{");
            // A bucket's keys and endpoint never come from the DAG (LowCodeCredentials).
            assertThat(dag).contains("\"access_key\":\"${AWS_ACCESS_KEY_ID}\"", "\"secret_key\":\"${AWS_SECRET_ACCESS_KEY}\"",
                    "\"endpoint\":\"${AWS_ENDPOINT_URL}\"");
        }
    }

    @Test
    @DisplayName("version order: numeric segment by segment")
    void versions() {
        assertThat(List.of("1.10.0", "1.2", "1.9.0", "0.1", "1.2.1").stream().sorted(LowCodeManager.VERSIONS).toList())
                .containsExactly("0.1", "1.2", "1.2.1", "1.9.0", "1.10.0");
    }
}
