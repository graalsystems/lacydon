// SPDX-License-Identifier: Apache-2.0
package graal.systems.code.api;

import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.LowCodeRunRepositoryAdapter;
import graal.systems.code.domain.CodeManager;
import graal.systems.core.AuthenticationType;
import graal.systems.core.BlobMetadata;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.StringBlob;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.MimeType;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End to end on the REAL route ({@code RestApiConfig#codeApiRouterFunction}), the real handler and
 * the real {@link CodeManager}: the init container posts {@code job_id} and {@code run_id}, the job's
 * identity receives the code of the frozen definition; any other identity, and an unknown run, receive the
 * SAME 404 (security review of 2026-09-30, items 3, 4 and 8).
 */
class CodeHandlerRunDownloadTest {

    private static final String FROZEN = "{\"id\":\"dag\",\"tasks\":[]}";

    private final InterpreterAdapter interpreter = Mockito.mock(InterpreterAdapter.class);
    private final LowCodeRunRepositoryAdapter runs = Mockito.mock(LowCodeRunRepositoryAdapter.class);
    private final TenantWebArgumentResolver tenants = Mockito.mock(TenantWebArgumentResolver.class);
    private final AtomicReference<String> caller = new AtomicReference<>();
    private WebTestClient client;

    @BeforeEach
    void before() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Mockito.when(this.tenants.getTenant(ArgumentMatchers.any())).thenReturn(Mono.just(tenant));
        Mockito.when(this.interpreter.isSupported(ArgumentMatchers.any(), ArgumentMatchers.eq("etl"), ArgumentMatchers.eq("pandas"))).thenReturn(true);
        Mockito.when(this.interpreter.isValid(FROZEN, "etl", "pandas")).thenReturn(Mono.just(true));
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("etl_code_archive.zip");
        metadata.setContentType(MimeType.valueOf("application/zip"));
        metadata.setSize(3L);
        Mockito.when(this.interpreter.translate(FROZEN, "etl", "pandas")).thenReturn(Mono.just(new StringBlob(metadata, "zip")));
        Mockito.when(this.runs.findLowCodeRun(ArgumentMatchers.any(), ArgumentMatchers.eq("job-id"), ArgumentMatchers.eq("run-id")))
                .thenReturn(Mono.just(new LowCodeRunRepositoryAdapter.LowCodeRun("identity-id", "pandas", FROZEN)));
        Mockito.when(this.runs.findLowCodeRun(ArgumentMatchers.any(), ArgumentMatchers.eq("job-id"), ArgumentMatchers.eq("unknown")))
                .thenReturn(Mono.empty());

        CodeHandler handler = new CodeHandler(this.tenants, new CodeManager(List.of(this.interpreter), this.runs));
        RouterFunction<?> routes = new RestApiConfig(JsonMapper.builder().build()).codeApiRouterFunction(handler,
                new LowCodeHandler(this.tenants, Mockito.mock(graal.systems.code.port.LowCodeManagerInputPort.class)));
        WebFilter authentication = (exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(client(this.caller.get())));
        this.client = WebTestClient.bindToRouterFunction(routes).webFilter(authentication).build();
    }

    private WebTestClient.ResponseSpec download(String runId) {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("job_id", "job-id");
        body.part("run_id", runId);
        return this.client.post().uri("/api/v1/code?download&source=etl&destination=pandas")
                .header("X-Tenant", "energie-demo")
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange();
    }

    @Test
    @DisplayName("the job identity receives the archive translated from the frozen definition")
    void theJobIdentityGetsTheArchive() {
        this.caller.set("identity-id");
        byte[] zip = download("run-id").expectStatus().isOk().expectBody(byte[].class).returnResult().getResponseBody();
        assertThat(new String(zip)).isEqualTo("zip");
        Mockito.verify(this.interpreter).translate(FROZEN, "etl", "pandas");
    }

    @Test
    @DisplayName("another identity and an unknown run: the same 404, byte for byte")
    void anotherIdentityAndAnUnknownRunLookTheSame() {
        this.caller.set("other-identity");
        String notYours = download("run-id").expectStatus().isNotFound().expectBody(String.class).returnResult().getResponseBody();
        this.caller.set("other-identity");
        String unknown = download("unknown").expectStatus().isNotFound().expectBody(String.class).returnResult().getResponseBody();
        assertThat(notYours).contains("RUN_NOT_FOUND");
        assertThat(notYours.replace("run-id", "X")).isEqualTo(unknown.replace("unknown", "X"));
        Mockito.verify(this.interpreter, Mockito.never()).translate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    private static InternalAuthentication client(String clientId) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("azp", clientId).subject(clientId)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        return new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }
}
