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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.cache.CacheMono;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.netty.http.client.HttpClient;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

@Service
public class PublicIpServiceManager {

    private String AWS = "https://ip-ranges.amazonaws.com/ip-ranges.json";
    private String GCP = "https://www.gstatic.com/ipranges/cloud.json";
    private String AZURE = "https://www.microsoft.com/en-us/download/details.aspx?id=56519";
    private String AZURE_BASE = "https://download.microsoft.com/download/7/1/D/71D86715-5596-4529-9B13-DA13A5DE5B63/";

    private Cache<String, List<ServiceProviderIpRange>> cache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(60))
            .build();

    private WebClient client;

    private final static String ANY_REGION = "_____any";

    /**
     * Les sources des plages d'IP, redirigées par un test vers un serveur local (les vraies sont
     * celles des champs ci-dessus) : sans quoi ce code ne se testait qu'en téléchargeant les plages
     * d'AWS, de GCP et d'Azure pour de vrai.
     */
    PublicIpServiceManager withSources(String aws, String gcp, String azurePage, String azureBase) {
        this.AWS = aws;
        this.GCP = gcp;
        this.AZURE = azurePage;
        this.AZURE_BASE = azureBase;
        return this;
    }

    @PostConstruct
    public void init() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                .responseTimeout(Duration.ofMillis(5000))
                .doOnConnected(conn ->
                        conn.addHandlerLast(new ReadTimeoutHandler(5000, TimeUnit.MILLISECONDS))
                                .addHandlerLast(new WriteTimeoutHandler(5000, TimeUnit.MILLISECONDS)));

        final int size = 16 * 1024 * 1024;
        final ExchangeStrategies strategies = ExchangeStrategies.builder()
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(size))
                .build();

        this.client = WebClient.builder()
                .exchangeStrategies(strategies)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    public Mono<List<ServiceProviderIpRange>> findPublicIpsForService(String service) {
        return switch (service.toLowerCase(Locale.ROOT)) {
            case "aws", "amazon", "eks" -> fromCache("aws", loadAws());
            case "gcp", "google", "gke" -> fromCache("gcp", loadGcp());
            case "azure", "microsoft", "aks" -> fromCache("azure", loadAzure());
            default -> Mono.just(List.of());
        };
    }

    public Mono<List<ServiceProviderIpRange>> findAnyPublicIpsForServiceAndRegion(String service, String region) {
        return this.findPublicIpsForServiceAndRegion(service, region, true);
    }

    public Mono<List<ServiceProviderIpRange>> findPublicIpsForServiceAndRegion(String service, String region, boolean withAny) {
        return this.findPublicIpsForService(service)
                .map(i -> i.stream()
                        .filter(p -> region.toLowerCase(Locale.ROOT).equals(p.getRegion()) || withAny && ANY_REGION.equals(p.getRegion()))
                        .collect(Collectors.toList())
                );
    }

    private Mono<List<ServiceProviderIpRange>> fromCache(String entry, Mono<List<ServiceProviderIpRange>> load) {
        return CacheMono
                .lookup(key -> Mono.justOrEmpty(this.cache.getIfPresent(entry))
                        .map(Signal::next), entry)
                .onCacheMissResume(load)
                .andWriteWith((key, signal) -> Mono.fromRunnable(() ->
                        Optional.ofNullable(signal.get())
                                .ifPresent(value -> this.cache.put(key, value))));
    }

    private Mono<List<ServiceProviderIpRange>> loadAzure() {
        return this.client
                .get()
                .uri(AZURE)
                .retrieve()
                .bodyToMono(String.class)
                .flatMap(response -> {
                    int fileStartIndex = response.indexOf("ServiceTags_Public_");
                    int fileEndIndex = response.indexOf(".json", fileStartIndex);
                    String file = response.substring(fileStartIndex, fileEndIndex);

                    return this.client
                            .get()
                            .uri(AZURE_BASE + file + ".json")
                            .accept(MediaType.APPLICATION_OCTET_STREAM)
                            .retrieve()
                            .bodyToMono(byte[].class)
                            .map(raw -> parseAzure(raw));
                });
    }

    protected List<ServiceProviderIpRange> parseAzure(byte[] raw) {
        // S1 : Jackson 3 ne declare plus d'IOException verifiee (JacksonException est non verifiee).
        JsonNode json = new ObjectMapper().readValue(raw, JsonNode.class);
        return StreamSupport.stream(json.get("values").spliterator(), true)
                .filter(i ->
                        i.get("properties").get("addressPrefixes") != null)
                .flatMap(n -> {
                            String name = n.get("name").textValue().toLowerCase(Locale.ROOT);
                            String[] parts = name.split("\\.");
                            JsonNode properties = n.get("properties");

                            JsonNode value = properties.get("addressPrefixes");
                            return StreamSupport.stream(value.spliterator(), true)
                                    .map(i -> {
                                        ServiceProviderIpRange publicIp = new ServiceProviderIpRange();
                                        publicIp.setService("azure");
                                        publicIp.setPrefix(i.textValue());

                                        String region;
                                        JsonNode rawRegion = properties.get("region");
                                        if (rawRegion != null && StringUtils.isNotBlank(rawRegion.textValue()) && parts.length == 2) {
                                            region = parts[1];
                                        } else {
                                            region = ANY_REGION;
                                        }
                                        publicIp.setRegion(region);

                                        return publicIp;
                                    });
                        }
                ).collect(Collectors.toList());
    }

    private Mono<List<ServiceProviderIpRange>> loadGcp() {
        return this.client
                .get()
                .uri(GCP)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .map(response -> StreamSupport.stream(response.get("prefixes").spliterator(), true).map(n -> {
                    ServiceProviderIpRange publicIp = new ServiceProviderIpRange();
                    publicIp.setService("gcp");
                    JsonNode ipPrefix = n.get("ipv4Prefix");
                    if (ipPrefix == null) {
                        ipPrefix = n.get("ipv6Prefix");
                    }
                    publicIp.setPrefix(ipPrefix.textValue());
                    publicIp.setRegion(n.get("scope").textValue().toLowerCase(Locale.ROOT));
                    return publicIp;
                }).collect(Collectors.toList()));
    }

    private Mono<List<ServiceProviderIpRange>> loadAws() {
        return this.client
                .get()
                .uri(AWS)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .map(response -> StreamSupport.stream(response.get("prefixes").spliterator(), true).map(n -> {
                    ServiceProviderIpRange publicIp = new ServiceProviderIpRange();
                    publicIp.setService("aws");
                    publicIp.setRegion(n.get("region").textValue().toLowerCase(Locale.ROOT));
                    publicIp.setPrefix(n.get("ip_prefix").textValue());
                    return publicIp;
                }).collect(Collectors.toList()));
    }
}
