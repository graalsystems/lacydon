package graal.systems.firewall.api;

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

import tools.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.http.MediaType;
import org.springframework.http.codec.HttpMessageReader;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;

import static org.springframework.web.reactive.function.server.RequestPredicates.accept;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

@EnableWebFlux
@Configuration
/*
 * Le perimetre : graal.systems.firewall.api, MOINS graal.systems.firewall.api.common. Ce sous-paquet
 * est celui de firewall/extensions/common-rest-api, importe par EngagementModule sous son propre
 * drapeau (graal.firewall.common-rest-api.enabled). Sans l'exclusion, ce balayage le ramassait
 * dans graal-api (tous les jars sur le classpath) et le drapeau ne coupait rien : « debordement »
 * mesure par FeatureFlagsContractTest (C7, 2026-09-28).
 */
@ComponentScan(basePackageClasses = RestApiConfig.class,
        excludeFilters = {@ComponentScan.Filter(type = FilterType.REGEX,
                pattern = "graal\\.systems\\.firewall\\.api\\.common\\..*"),
                @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class)})
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RestApiConfig implements WebFluxConfigurer {

    /**
     * S1 : {@code JacksonJsonEncoder}/{@code Decoder} de Spring 7 prennent un {@code JsonMapper}
     * (Jackson 3) et non plus un {@code ObjectMapper} (Jackson 2). Le bean auto-configuré par
     * Boot 4 est bien un {@code JsonMapper}.
     */
    private final JsonMapper jsonMapper;

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(this.jsonMapper));
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(this.jsonMapper));
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public CodecCustomizer codecCustomizer() {
        return (codecs) -> codecs.defaultCodecs().configureDefaultCodec((codec) -> {
            if (codec instanceof MultipartHttpMessageReader) {
                HttpMessageReader<Part> partReader = ((MultipartHttpMessageReader) codec).getPartReader();
                if (partReader instanceof DefaultPartHttpMessageReader) {
                    ((DefaultPartHttpMessageReader) partReader).setMaxHeadersSize(10 * 1024);
                }
            }
        });
    }

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    @Bean
    /**
     * S2 (CoreBeans, etape 3 de l'ordre anti-casse) : le bean est nomme <strong>firewallApiRouterFunction</strong>
     * et non plus {@code apiRouterFunction}. Les huit modules REST declaraient le meme nom ; une
     * fois reunis dans le contexte unique de {@code app}, sept routeurs sur huit auraient disparu
     * — c'est exactement la panne silencieuse que redoute {@code docs/plan-relance.md}. WebFlux
     * compose TOUS les beans {@code RouterFunction} du contexte, il suffit donc qu'ils aient des
     * noms distincts.
     */
    public RouterFunction<?> firewallApiRouterFunction(
            FirewallRuleHandler firewallRuleHandler
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 ->
                        v1

                                .path("/firewall/rules", api -> api
                                        .GET("", accept(Constants.DATA_FIREWALL_RULE), firewallRuleHandler::findFirewallRules)
                                        .GET("/check/{ip}", accept(Constants.DATA_FIREWALL_RULE), firewallRuleHandler::checkAccess)
                                        .GET("/{rule_id}", accept(Constants.DATA_FIREWALL_RULE), firewallRuleHandler::findFirewallRuleById)
                                        .POST("", accept(Constants.DATA_FIREWALL_RULE).and(RequestPredicates.contentType(Constants.DATA_FIREWALL_RULE)), firewallRuleHandler::createFirewallRule)
                                        .PATCH("/{rule_id}", accept(Constants.DATA_FIREWALL_RULE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), firewallRuleHandler::updateFirewallRule)
                                        .DELETE("/{rule_id}", firewallRuleHandler::deleteFirewallRuleById)
                                )
                )
                .build();
    }
}
