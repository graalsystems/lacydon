package graal.systems.network;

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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PublicIpsTests {

    /**
     * Les trois sources servies par un serveur local : l'ancien test téléchargeait les vraies plages
     * d'Azure (rouge sans réseau) et n'affirmait rien.
     */
    @Test
    public void test() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.Map<String, String> bodies = java.util.Map.of(
                "/azure/page", "<html><a href=\"https://download.microsoft.com/x/ServiceTags_Public_20261001.json\">télécharger</a></html>",
                "/azure/base/ServiceTags_Public_20261001.json", """
                        {"values": [
                          {"name": "AzureCloud.francecentral", "properties": {"region": "francecentral", "addressPrefixes": ["20.40.0.0/16", "20.41.0.0/16"]}},
                          {"name": "AzureCloud", "properties": {"region": "", "addressPrefixes": ["13.64.0.0/11"]}},
                          {"name": "AzureCloud.westeurope", "properties": {"region": "westeurope", "addressPrefixes": ["40.74.0.0/15"]}},
                          {"name": "SansPrefixes", "properties": {}}
                        ]}""",
                "/aws", """
                        {"prefixes": [{"ip_prefix": "3.5.140.0/22", "region": "EU-WEST-3"}]}""",
                "/gcp", """
                        {"prefixes": [{"ipv4Prefix": "34.1.208.0/20", "scope": "europe-west9"}, {"ipv6Prefix": "2600:1900::/35", "scope": "europe-west9"}]}""");
        server.createContext("/", exchange -> {
            String body = bodies.get(exchange.getRequestURI().getPath());
            byte[] bytes = (body == null ? "" : body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", exchange.getRequestURI().getPath().startsWith("/azure/page") ? "text/html" : "application/json");
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PublicIpServiceManager publicIps = new PublicIpServiceManager().withSources(base + "/aws", base + "/gcp", base + "/azure/page", base + "/azure/base/");
            publicIps.init();

            List<ServiceProviderIpRange> azure = publicIps.findPublicIpsForService("azure").block();
            assertThat(azure).extracting(ServiceProviderIpRange::getPrefix)
                    .containsExactlyInAnyOrder("20.40.0.0/16", "20.41.0.0/16", "13.64.0.0/11", "40.74.0.0/15");
            assertThat(publicIps.findAnyPublicIpsForServiceAndRegion("azure", "francecentral").block())
                    .as("la région et les plages sans région").extracting(ServiceProviderIpRange::getPrefix)
                    .containsExactlyInAnyOrder("20.40.0.0/16", "20.41.0.0/16", "13.64.0.0/11");
            assertThat(publicIps.findPublicIpsForServiceAndRegion("azure", "FranceCentral", false).block())
                    .as("la région seule, sans tenir compte de la casse").extracting(ServiceProviderIpRange::getPrefix)
                    .containsExactlyInAnyOrder("20.40.0.0/16", "20.41.0.0/16");

            assertThat(publicIps.findPublicIpsForServiceAndRegion("aws", "eu-west-3", false).block())
                    .extracting(ServiceProviderIpRange::getPrefix).containsExactly("3.5.140.0/22");
            assertThat(publicIps.findPublicIpsForService("gke").block())
                    .extracting(ServiceProviderIpRange::getPrefix).containsExactlyInAnyOrder("34.1.208.0/20", "2600:1900::/35");
        } finally {
            server.stop(0);
        }
    }
}
