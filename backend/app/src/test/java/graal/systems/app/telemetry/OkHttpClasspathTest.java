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
 * A single okhttp on the classpath (edge e2e bench, 2026-10-19): the OTLP exporter of
 * {@code spring-boot-starter-opentelemetry} brought {@code okhttp-jvm} 5.x, which contains the SAME
 * {@code okhttp3.*} classes as the okhttp 4.12.0 pinned for minio, but requires okio >= 3.16. The
 * 5.x classes came first: {@code POST /tenants/{id}/storage} failed with a 500
 * ({@code NoSuchMethodError okio.Okio.socket}).
 */
class OkHttpClasspathTest {

    @Test
    @DisplayName("okhttp3.OkHttpClient exists only once on the classpath, and it is the pinned 4.x")
    void singleOkHttp() throws Exception {
        List<URL> copies = Collections.list(getClass().getClassLoader().getResources("okhttp3/OkHttpClient.class"));
        assertThat(copies).as("jars that carry okhttp3.OkHttpClient: %s", copies).hasSize(1);
        assertThat(okhttp3.OkHttp.VERSION).startsWith("4.");
    }

    @Test
    @DisplayName("a real HTTP call through okhttp succeeds (okio compatible)")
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
