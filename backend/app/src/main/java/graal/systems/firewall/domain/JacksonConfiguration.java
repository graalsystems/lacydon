package graal.systems.firewall.domain;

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

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import graal.systems.firewall.json.CoreJacksonConfigurer;
import graal.systems.common.CsvExporter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


@Configuration
public class JacksonConfiguration {

    /**
     * S1 : en Jackson 3, {@code ObjectMapper} est immuable — plus de {@code registerModule},
     * {@code addMixIn} ni {@code enable}. La configuration passe par le constructeur de mapper,
     * exposé par Boot 4 sous la forme d'un {@link JsonMapperBuilderCustomizer}. L'ancien
     * {@code @PostConstruct} qui mutait le bean {@code ObjectMapper} partagé n'a plus d'équivalent.
     */
    /**
     * S2 : nomme par service (firewallJsonMapperBuilderCustomizer) et non plus
     * {@code graalJsonMapperBuilderCustomizer}. Les neuf services enregistrent chacun LEURS
     * mixins sur le constructeur de mapper partage : les neuf beans doivent coexister. Avec le
     * meme nom, huit disparaissaient — le demarrage de {@code app} echouait sur
     * {@code BeanDefinitionOverrideException}, ce qui est la bonne facon d'echouer.
     */
    @Bean
    public JsonMapperBuilderCustomizer firewallJsonMapperBuilderCustomizer() {
        return CoreJacksonConfigurer::configure;
    }

    /**
     * L'export CSV doit voir les mêmes mixins que le JSON. Avant la montée, {@code CsvExporter}
     * les recopiait depuis l'{@code ObjectMapper} par réflexion sur les champs privés de Jackson ;
     * on lui passe maintenant directement le configurateur.
     */
    @Autowired
    public void configurerExportCsv(CsvExporter csvExporter) {
        csvExporter.configure(CoreJacksonConfigurer::configure);
    }

}
