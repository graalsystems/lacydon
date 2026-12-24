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
 * A page goes on the wire in the shape of the CONTRACT ({@code common-v100.yaml#/components/schemas/Page}:
 * {@code number}, {@code size}, {@code total}, {@code pages}...), the one that {@code PageMixin} describes.
 *
 * <h2>What workstream C6 changed, and why this test exists</h2>
 * <p>Until C6, Spring Cloud OpenFeign was on the classpath of {@code graal-api}, and its
 * {@code FeignAutoConfiguration.FeignJacksonConfiguration} registered two {@code JacksonModule}
 * ({@code PageJacksonModule}, {@code SortJacksonModule}). Boot adds them to the application mapper,
 * and a module sets its mixins AFTER the {@code JsonMapperBuilderCustomizer}s: the Feign mixin of
 * {@code Page} overwrote {@code PageMixin}. Measured on 2026-09-27 with the same nine configurers
 * as the application, with then without the two modules:</p>
 * <pre>
 *   with    : {"content":[..],...,"pageable":{...},"size":2,"sort":[{...}],"totalElements":10,"totalPages":5}
 *             and a non-paginated page (new PageImpl(list)): UnsupportedOperationException, hence 500
 *   without : {"content":[..],...,"pages":5,"size":2,"sort":{...},"total":10}
 * </pre>
 * <p>This is the gap that the console had measured on the real API
 * ({@code web/packages/api/src/page.ts}: "the backend serializes the Spring Data page as is")
 * and that {@code toPage} absorbs by accepting both shapes. Without Feign, the page takes back the shape
 * of the contract, and the 500 of non-paginated pages ({@code PageMixin}, S2) really disappears.</p>
 *
 * <p>The mapper is built as in the application: {@code JacksonAutoConfiguration} and the nine
 * {@code JsonMapperBuilderCustomizer}s of the modules. A Jackson module that came back through a
 * dependency would also change the bean inventory ({@code BeanDefinitionInventoryTest}).</p>
 */
class PageWireFormatTest {

    private static ConfigurableApplicationContext context;
    private static JsonMapper mapper;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(JacksonAutoConfiguration.class)
    static class TheNineConfigurers {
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
        context = new SpringApplicationBuilder(TheNineConfigurers.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                // application.yml (app test classpath) sets web-application-type: reactive, and
                // carries no spring.jackson setting: we do not read it.
                .run("--spring.main.web-application-type=none", "--spring.config.name=page-wire-format-test");
        mapper = context.getBean(JsonMapper.class);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @Test
    @DisplayName("a page comes out with total and pages, without pageable or totalElements")
    void aPageHasTheContractShape() {
        Page<String> page = new PageImpl<>(List.of("a", "b"), PageRequest.of(1, 2, Sort.by(Sort.Direction.DESC, "name")), 10);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(page));

        assertThat(json.get("total").asLong()).isEqualTo(10);
        assertThat(json.get("pages").asInt()).isEqualTo(5);
        assertThat(json.get("number").asInt()).isEqualTo(1);
        assertThat(json.get("size").asInt()).isEqualTo(2);
        assertThat(json.has("pageable")).as("pageable is in no contract").isFalse();
        assertThat(json.has("totalElements")).isFalse();
        assertThat(json.has("totalPages")).isFalse();
        // `content` is not in the Page schema of the contract ("minimal Page response without
        // content property") but it is what toPage (web/packages/api/src/page.ts) and
        // dev/seed (api.py, `liste`) read: it must stay, in order.
        assertThat(json.get("content").isArray()).isTrue();
        assertThat(json.get("content").size()).isEqualTo(2);
        assertThat(json.get("content").get(0).asString()).isEqualTo("a");
        assertThat(json.get("content").get(1).asString()).isEqualTo("b");
        // `sort` is not in the contract either, and no client reads it (checked on
        // 2026-09-28: neither the console, nor @graal/api, nor dev/seed). Its shape changed at C6: an
        // array of orders as long as Feign's SortJacksonModule was there, Spring Data's Sort bean
        // since. We freeze it here so that a new change is visible; the shape itself
        // remains to be validated (PageMixin carries a @JsonIgnore on a `sort` field that PageImpl does not have,
        // and which therefore ignores nothing).
        assertThat(json.get("sort").isObject()).as("sort: the Spring Data Sort object, no longer an array").isTrue();
        assertThat(json.get("sort").get("sorted").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("an unpaged page serializes (it returned 500 as long as the Feign mixin won)")
    void anUnpagedPageSerializes() {
        JsonNode json = mapper.readTree(mapper.writeValueAsString(new PageImpl<>(List.of("a"))));

        assertThat(json.get("total").asLong()).isEqualTo(1);
        assertThat(json.get("pages").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("no spring-cloud Jackson module in the mapper")
    void noSpringCloudModule() {
        assertThat(mapper.registeredModules())
                .extracting(m -> m.getModuleName())
                .doesNotContain("PageJacksonModule", "SortModule");
    }
}
