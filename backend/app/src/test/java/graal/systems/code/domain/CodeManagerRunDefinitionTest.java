// SPDX-License-Identifier: Apache-2.0
package graal.systems.code.domain;

import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.LowCodeRunRepositoryAdapter;
import graal.systems.core.AuthenticationType;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.StringBlob;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.MimeType;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * fix/lowcode-definition (2026-09-29) : l'init-container {@code low-code} n'envoie plus la définition
 * du DAG, seulement la référence de son run ; le code est traduit depuis la définition STOCKÉE, et
 * seule l'identité du job l'obtient.
 */
class CodeManagerRunDefinitionTest {

    private static final String DEFINITION = "{\"id\":\"dag\",\"tasks\":[]}";

    private final InterpreterAdapter interpreter = Mockito.mock(InterpreterAdapter.class);
    private final LowCodeRunRepositoryAdapter runs = Mockito.mock(LowCodeRunRepositoryAdapter.class);
    private final Tenant tenant = new Tenant();
    private CodeManager codeManager;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.codeManager = new CodeManager(List.of(this.interpreter), this.runs);
        Mockito.when(this.interpreter.isSupported(Mockito.any(), Mockito.eq("etl"), Mockito.eq("pandas"))).thenReturn(true);
        Mockito.when(this.runs.findLowCodeRun(this.tenant, "job-id", "run-id"))
                .thenReturn(Mono.just(new LowCodeRunRepositoryAdapter.LowCodeRun("identity-id", "pandas", DEFINITION)));
    }

    @Test
    @DisplayName("l'identité du job obtient le code de SA définition stockée")
    void theJobIdentityGetsTheStoredDefinitionCode() {
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("etl_code_archive.zip");
        metadata.setContentType(MimeType.valueOf("application/zip"));
        Blob zip = new StringBlob(metadata, "zip");
        Mockito.when(this.interpreter.isValid(DEFINITION, "etl", "pandas")).thenReturn(Mono.just(true));
        Mockito.when(this.interpreter.translate(DEFINITION, "etl", "pandas")).thenReturn(Mono.just(zip));

        Blob result = as("identity-id", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "run-id")).block();

        assertThat(result).isSameAs(zip);
        Mockito.verify(this.interpreter).translate(DEFINITION, "etl", "pandas");
    }

    @Test
    @DisplayName("une autre identité, ou un utilisateur, reçoit la même réponse qu'un run inconnu : RUN_NOT_FOUND")
    void anotherCallerIsRefused() {
        assertThatThrownBy(() -> as("autre-identite", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "run-id")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("RUN_NOT_FOUND");
        assertThatThrownBy(() -> this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "run-id").block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("RUN_NOT_FOUND");
        Mockito.verify(this.interpreter, Mockito.never()).translate(Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("un run inconnu, ou un autre langage que celui du run : RUN_NOT_FOUND, le même message")
    void unknownRunOrWrongMode() {
        Mockito.when(this.runs.findLowCodeRun(this.tenant, "job-id", "inconnu")).thenReturn(Mono.empty());
        Mockito.when(this.interpreter.isSupported(Mockito.any(), Mockito.eq("etl"), Mockito.eq("pyspark"))).thenReturn(true);

        assertThatThrownBy(() -> as("identity-id", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "inconnu")).block())
                .hasMessageContaining("RUN_NOT_FOUND");
        assertThatThrownBy(() -> as("identity-id", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pyspark", "job-id", "run-id")).block())
                .hasMessageContaining("RUN_NOT_FOUND");
    }

    private static <T> Mono<T> as(String clientId, Mono<T> mono) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("azp", clientId).subject(clientId)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        InternalAuthentication authentication = new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }
}
