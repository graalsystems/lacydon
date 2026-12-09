package graal.systems.app.contract;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Une page sort sur le fil dans la forme du CONTRAT ({@code common-v100.yaml#/components/schemas/Page} :
 * {@code number}, {@code size}, {@code total}, {@code pages}...), celle que {@code PageMixin} decrit.
 *
 * <h2>Ce que le chantier C6 a change, et pourquoi ce test existe</h2>
 * <p>Jusqu'au C6, Spring Cloud OpenFeign etait sur le classpath de {@code graal-api}, et son
 * {@code FeignAutoConfiguration.FeignJacksonConfiguration} enregistrait deux {@code JacksonModule}
 * ({@code PageJacksonModule}, {@code SortJacksonModule}). Boot les ajoute au mapper de l'application,
 * et un module pose ses mixins APRES les {@code JsonMapperBuilderCustomizer} : le mixin Feign de
 * {@code Page} ecrasait {@code PageMixin}. Mesure le 2026-09-27 avec les memes neuf configurateurs
 * que l'application, avec puis sans les deux modules :</p>
 * <pre>
 *   avec  : {"content":[..],...,"pageable":{...},"size":2,"sort":[{...}],"totalElements":10,"totalPages":5}
 *           et une page non paginee (new PageImpl(liste)) : UnsupportedOperationException, donc 500
 *   sans  : {"content":[..],...,"pages":5,"size":2,"sort":{...},"total":10}
 * </pre>
 * <p>C'est l'ecart que la console avait mesure sur la vraie API
 * ({@code web/packages/api/src/page.ts} : « le backend serialise la page Spring Data telle quelle »)
 * et que {@code toPage} absorbe en acceptant les deux formes. Sans Feign, la page reprend la forme
 * du contrat, et le 500 des pages non paginees ({@code PageMixin}, S2) disparait vraiment.</p>
 *
 * <p>Le mapper est construit comme dans l'application : {@code JacksonAutoConfiguration} et les neuf
 * {@code JsonMapperBuilderCustomizer} des modules. Un module Jackson qui reviendrait par une
 * dependance ferait aussi changer l'inventaire des beans ({@code BeanDefinitionInventoryTest}).</p>
 */
class PageWireFormatTest {

    private static ConfigurableApplicationContext context;
    private static JsonMapper mapper;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(JacksonAutoConfiguration.class)
    static class LesNeufConfigurateurs {
        @Bean JsonMapperBuilderCustomizer billing() { return graal.systems.billing.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer code() { return graal.systems.code.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer firewall() { return graal.systems.firewall.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer iam() { return graal.systems.iam.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer meta() { return graal.systems.meta.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer notification() { return graal.systems.notification.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer support() { return graal.systems.support.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer system() { return graal.systems.system.json.CoreJacksonConfigurer::configure; }
        @Bean JsonMapperBuilderCustomizer tenant() { return graal.systems.tenant.json.CoreJacksonConfigurer::configure; }
    }

    @BeforeAll
    static void start() {
        context = new SpringApplicationBuilder(LesNeufConfigurateurs.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                // application.yml (classpath de test d'app) pose web-application-type: reactive, et
                // ne porte aucun reglage spring.jackson : on ne le lit pas.
                .run("--spring.main.web-application-type=none", "--spring.config.name=page-wire-format-test");
        mapper = context.getBean(JsonMapper.class);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @Test
    @DisplayName("une page sort avec total et pages, sans pageable ni totalElements")
    void aPageHasTheContractShape() {
        Page<String> page = new PageImpl<>(List.of("a", "b"), PageRequest.of(1, 2, Sort.by(Sort.Direction.DESC, "name")), 10);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(page));

        assertThat(json.get("total").asLong()).isEqualTo(10);
        assertThat(json.get("pages").asInt()).isEqualTo(5);
        assertThat(json.get("number").asInt()).isEqualTo(1);
        assertThat(json.get("size").asInt()).isEqualTo(2);
        assertThat(json.has("pageable")).as("pageable n'est dans aucun contrat").isFalse();
        assertThat(json.has("totalElements")).isFalse();
        assertThat(json.has("totalPages")).isFalse();
        // `content` n'est pas dans le schema Page du contrat (« minimal Page response without
        // content property ») mais c'est lui que lisent toPage (web/packages/api/src/page.ts) et
        // dev/seed (api.py, `liste`) : il doit rester, dans l'ordre.
        assertThat(json.get("content").isArray()).isTrue();
        assertThat(json.get("content").size()).isEqualTo(2);
        assertThat(json.get("content").get(0).asString()).isEqualTo("a");
        assertThat(json.get("content").get(1).asString()).isEqualTo("b");
        // `sort` n'est pas non plus dans le contrat, et aucun client ne le lit (verifie le
        // 2026-09-28 : ni la console, ni @graal/api, ni dev/seed). Sa forme a change au C6 : un
        // tableau d'ordres tant que le SortJacksonModule de Feign etait la, le bean Sort de Spring
        // Data depuis. On la fige ici pour qu'un nouveau changement se voie ; la forme elle-meme
        // reste a valider (PageMixin porte un @JsonIgnore sur un champ `sort` que PageImpl n'a pas,
        // et qui n'ignore donc rien).
        assertThat(json.get("sort").isObject()).as("sort : l'objet Sort de Spring Data, plus un tableau").isTrue();
        assertThat(json.get("sort").get("sorted").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("une page non paginee se serialise (elle rendait 500 tant que le mixin Feign gagnait)")
    void anUnpagedPageSerializes() {
        JsonNode json = mapper.readTree(mapper.writeValueAsString(new PageImpl<>(List.of("a"))));

        assertThat(json.get("total").asLong()).isEqualTo(1);
        assertThat(json.get("pages").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("aucun module Jackson de spring-cloud dans le mapper")
    void noSpringCloudModule() {
        assertThat(mapper.registeredModules())
                .extracting(m -> m.getModuleName())
                .doesNotContain("PageJacksonModule", "SortModule");
    }
}
