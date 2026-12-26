package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.channel.ChannelOption;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** The HTTPS calls to the engines: no redirect followed, each engine trusted by its own certificate and name. */
class EngineClient {

    /** A page is asked with a long poll of a second or so; an engine silent for this long is gone. */
    private static final Duration PATIENCE = Duration.ofSeconds(60);
    private static final int BOUND = 1_000;

    private final Map<String, WebClient> clients = new ConcurrentHashMap<>();

    /** @param body {@code null}: none */
    <T> Mono<T> exchange(SqlEngineAddresses.Address address, HttpMethod method, String path, HttpHeaders headers, String body,
                         Function<ClientResponse, Mono<T>> answer) {
        return Mono.defer(() -> {
            WebClient.RequestBodySpec request = client(address.certificate()).method(method)
                    .uri(URI.create(address.base() + path))
                    .headers(h -> h.addAll(headers));
            WebClient.RequestHeadersSpec<?> ready = body == null ? request
                    : request.header(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
                            .bodyValue(body.getBytes(StandardCharsets.UTF_8));
            return ready.exchangeToMono(answer);
        });
    }

    private WebClient client(String certificate) {
        if (this.clients.size() >= BOUND) {
            this.clients.clear();
        }
        return this.clients.computeIfAbsent(certificate, EngineClient::build);
    }

    private static WebClient build(String certificate) {
        SslContext trust;
        try {
            trust = SslContextBuilder.forClient()
                    .trustManager(new ByteArrayInputStream(certificate.getBytes(StandardCharsets.US_ASCII)))
                    .build();
        } catch (SSLException e) {
            throw new IllegalStateException("the certificate of the engine cannot be read", e);
        }
        HttpClient http = HttpClient.create()
                .secure(spec -> spec.sslContext(trust).handlerConfigurator(handler -> {
                    SSLParameters parameters = handler.engine().getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    handler.engine().setSSLParameters(parameters);
                }))
                .followRedirect(false)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
                // The engine names the statements it has prepared in a header, which may be long.
                .httpResponseDecoder(decoder -> decoder.maxHeaderSize(512 * 1024))
                .responseTimeout(PATIENCE);
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(http)).build();
    }
}
