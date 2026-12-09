package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un seul okhttp sur le classpath (banc e2e edge, 2026-10-19) : l'exporteur OTLP de
 * {@code spring-boot-starter-opentelemetry} apportait {@code okhttp-jvm} 5.x, qui contient les MÊMES
 * classes {@code okhttp3.*} que l'okhttp 4.12.0 épinglé pour minio, mais exige okio >= 3.16. Les classes
 * 5.x passaient devant : {@code POST /tenants/{id}/storage} tombait en 500
 * ({@code NoSuchMethodError okio.Okio.socket}).
 */
class OkHttpClasspathTest {

    @Test
    @DisplayName("okhttp3.OkHttpClient n'existe qu'une fois sur le classpath, et c'est la 4.x épinglée")
    void singleOkHttp() throws Exception {
        List<URL> copies = Collections.list(getClass().getClassLoader().getResources("okhttp3/OkHttpClient.class"));
        assertThat(copies).as("jars qui portent okhttp3.OkHttpClient : %s", copies).hasSize(1);
        assertThat(okhttp3.OkHttp.VERSION).startsWith("4.");
    }

    @Test
    @DisplayName("un vrai appel HTTP par okhttp passe (okio compatible)")
    void aRealCallWorks() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (Response response = new OkHttpClient().newCall(new Request.Builder()
                .url("http://127.0.0.1:" + server.getAddress().getPort() + "/").build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            assertThat(response.body().string()).isEqualTo("ok");
        } finally {
            server.stop(0);
        }
    }
}
