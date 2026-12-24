package graal.systems.system.doc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.MediaType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;

/**
 * The files of the documentation page, loaded ONCE into memory (with their gzip version and their
 * digest). CLOSED list: a name absent from here is 404, whatever the content of the classpath — no
 * {@code RouterFunctions.resources} on a directory, hence neither path traversal nor file served by
 * accident (the {@code index.html} and {@code swagger-initializer.js} of the distribution point to
 * {@code petstore.swagger.io}: they never go out).
 *
 * <p>The Swagger UI distribution comes from the {@code org.webjars:swagger-ui} webjar; its directory carries
 * its version ({@code META-INF/resources/webjars/swagger-ui/<version>/}), read here from the classpath
 * rather than copied: a version upgrade of the pom has nothing else to touch. Two versions on the classpath
 * are a refusal at module startup.</p>
 */
public final class ApiDocAssets {

    static final String WEBJAR_PATTERN = "classpath*:META-INF/resources/webjars/swagger-ui/*/swagger-ui-bundle.js";
    static final MediaType JAVASCRIPT = MediaType.parseMediaType("text/javascript;charset=UTF-8");
    static final MediaType CSS = MediaType.parseMediaType("text/css;charset=UTF-8");
    static final MediaType HTML = MediaType.parseMediaType("text/html;charset=UTF-8");

    /** A served file: its content, its gzip version, its type, its digest (strong ETag). */
    public record Asset(byte[] bytes, byte[] gzip, MediaType mediaType, String etag) {
    }

    private final Map<String, Asset> assets;
    private final Asset page;
    private final String swaggerUiVersion;

    private ApiDocAssets(Map<String, Asset> assets, Asset page, String swaggerUiVersion) {
        this.assets = assets;
        this.page = page;
        this.swaggerUiVersion = swaggerUiVersion;
    }

    /** Reads the distribution and the page files from the classpath. */
    public static ApiDocAssets load() {
        try {
            Resource[] bundles = new PathMatchingResourcePatternResolver(ApiDocAssets.class.getClassLoader())
                    .getResources(WEBJAR_PATTERN);
            if (bundles.length != 1) {
                throw new IllegalStateException("swagger-ui: " + bundles.length + " distribution(s) on the classpath, only one expected ("
                        + WEBJAR_PATTERN + ")");
            }
            Resource bundle = bundles[0];
            String url = bundle.getURL().toString();
            String directory = url.substring(0, url.length() - "swagger-ui-bundle.js".length());
            String version = directory.substring(0, directory.length() - 1);
            version = version.substring(version.lastIndexOf('/') + 1);

            Map<String, Asset> assets = new LinkedHashMap<>();
            assets.put("swagger-ui-bundle.js", asset(read(bundle), JAVASCRIPT));
            assets.put("swagger-ui.css", asset(read(bundle.createRelative("swagger-ui.css")), CSS));
            assets.put("graal-docs.js", asset(classpath("api-docs/graal-docs.js"), JAVASCRIPT));
            assets.put("graal-docs.css", asset(classpath("api-docs/graal-docs.css"), CSS));
            Asset page = asset(classpath("api-docs/index.html"), HTML);
            return new ApiDocAssets(Map.copyOf(assets), page, version);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Optional<Asset> asset(String name) {
        return Optional.ofNullable(this.assets.get(name));
    }

    public Asset page() {
        return this.page;
    }

    public String swaggerUiVersion() {
        return this.swaggerUiVersion;
    }

    static Asset asset(byte[] bytes, MediaType mediaType) {
        return new Asset(bytes, gzip(bytes), mediaType, etag(bytes));
    }

    static String etag(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return "\"" + HexFormat.of().formatHex(digest, 0, 16) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] gzip(byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, bytes.length / 4));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static byte[] classpath(String path) throws IOException {
        try (InputStream in = ApiDocAssets.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException(path + " missing from the classpath");
            }
            return in.readAllBytes();
        }
    }

    private static byte[] read(Resource resource) throws IOException {
        try (InputStream in = resource.getInputStream()) {
            return in.readAllBytes();
        }
    }
}
