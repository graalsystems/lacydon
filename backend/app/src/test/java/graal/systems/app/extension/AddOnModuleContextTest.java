package graal.systems.app.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.GraalApplication;
import graal.systems.app.context.FullContext;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0130, end to end: a jar that the platform does not know is put on the classpath of the real
 * {@code graal-api}, with its auto-configuration, its changelog and one route — then taken away.
 */
class AddOnModuleContextTest {

    private static ReplicaTestDatabase db;

    @BeforeAll
    static void database() throws Exception {
        db = ReplicaTestDatabase.create("addon_module");
    }

    /** What the module's build would produce, directory entries included. */
    private static Path jar(Path directory) throws Exception {
        Path jar = directory.resolve("sample-module.jar");
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(out)) {
            for (String folder : List.of("META-INF/", "META-INF/spring/", "db/", "db/changelog/", "db/changelog/sample/")) {
                zip.putNextEntry(new JarEntry(folder));
                zip.closeEntry();
            }
            zip.putNextEntry(new JarEntry("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"));
            zip.write("com.example.addon.SampleModuleAutoConfiguration\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new JarEntry("db/changelog/sample/master.xml"));
            try (InputStream changelog = AddOnModuleContextTest.class.getResourceAsStream("/addon/sample-master.xml")) {
                changelog.transferTo(zip);
            }
            zip.closeEntry();
        }
        return jar;
    }

    private static ConfigurableApplicationContext start(ClassLoader classpath) {
        Map<String, String> properties = new LinkedHashMap<>(FullContext.properties());
        properties.put("spring.r2dbc.url", db.r2dbcUrl);
        properties.put("spring.r2dbc.username", db.user);
        properties.put("spring.r2dbc.password", db.password);
        properties.put("graal.liquibase.jdbc-url", db.jdbcUrl);
        properties.put("server.port", "0");
        properties.put("spring.main.banner-mode", "off");
        properties.put("logging.level.root", "WARN");
        List<String> args = new ArrayList<>();
        properties.forEach((name, value) -> args.add("--" + name + "=" + value));

        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(classpath);
        try {
            SpringApplication application = GraalApplication.application();
            application.setResourceLoader(new DefaultResourceLoader(classpath));
            return application.run(args.toArray(String[]::new));
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    private static Map.Entry<Integer, String> get(int port, String uri, String token) {
        var request = WebClient.create("http://localhost:" + port).get().uri(uri).accept(MediaType.ALL)
                .header("X-Tenant", FullContext.ADMIN_TENANT);
        return (token == null ? request : request.header("Authorization", "Bearer " + token))
                .exchangeToMono(r -> r.bodyToMono(String.class).defaultIfEmpty("").map(body -> Map.entry(r.statusCode().value(), body)))
                .block(Duration.ofSeconds(30));
    }

    private static List<String> column(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getString(1));
            }
            return values;
        }
    }

    @Test
    @DisplayName("a jar next to the platform brings its tables, its route and its line in GET /modules; without it, the "
            + "platform refuses to start because it guarded data")
    void aJarNextToThePlatform(@TempDir Path directory) throws Exception {
        try (URLClassLoader withModule = new URLClassLoader(new URL[]{jar(directory).toUri().toURL()}, getClass().getClassLoader());
             ConfigurableApplicationContext context = start(withModule)) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            String token = FullContext.platformAdminToken();

            Map.Entry<Integer, String> modules = get(port, "/api/v1/modules", token);
            assertThat(modules.getKey()).as(modules.getValue()).isEqualTo(200);
            assertThat(modules.getValue()).isEqualTo("{\"extension_api\":1,\"modules\":[{\"id\":\"sample\","
                    + "\"name\":\"Sample module\",\"version\":\"0.0.1\",\"features\":[\"greetings\"]}]}");
            assertThat(get(port, "/api/v1/modules/sample/greetings", token))
                    .isEqualTo(Map.entry(200, "{\"greetings\":[\"hello from the module\"]}"));

            // The security chain of the platform covers the module: nothing is served without a token.
            assertThat(get(port, "/api/v1/modules", null).getKey()).isEqualTo(401);
            assertThat(get(port, "/api/v1/modules/sample/greetings", null).getKey()).isEqualTo(401);
        }
        assertThat(column("select id || ' ' || version from s_system.platform_module where guards_data")).containsExactly("sample 0.0.1");
        assertThat(column("select id from s_sample.databasechangelog")).containsExactly("sample-1");

        assertThatThrownBy(() -> start(getClass().getClassLoader()).close())
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining("[sample]").hasMessageContaining("GRAAL_MODULES_REMOVED");
        assertThat(column("select text from s_sample.greeting")).as("the module's data stay").containsExactly("hello from the module");
    }
}
