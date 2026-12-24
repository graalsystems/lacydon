// SPDX-License-Identifier: Apache-2.0
package graal.systems.code.domain;

import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.TemplateCatalogAdapter;
import graal.systems.security.rbac.RbacService;
import graal.systems.code.adapter.TenantRegistryAdapter;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.StringBlob;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        classes = {DomainConfiguration.class})
public class CodeManagerTests {

    @MockitoBean
    protected InterpreterAdapter interpreterAdapter;

    @MockitoBean
    protected TenantRegistryAdapter tenantRegistryAdapter;

    // LowCodeManager (gallery and actions, 2026-10-06) is swept along with the domain.
    @MockitoBean
    protected TemplateCatalogAdapter templateCatalogAdapter;

    @MockitoBean
    protected RbacService rbacService;

    private Tenant tenant;
    private CodeManager codeManager;

    @BeforeEach
    public void before() {
        Mockito.reset(this.interpreterAdapter);
        this.codeManager = new CodeManager(List.of(this.interpreterAdapter));
        this.tenant = new Tenant();
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.interpreterAdapter);
    }

    @Test
    public void verifyCode() {

        String sasCode = "some sas code";
        BlobMetadata sasMetadata = new BlobMetadata();
        sasMetadata.setSize((long) sasCode.length());
        sasMetadata.setFilename("exec.sas");
        sasMetadata.setContentType(MimeType.valueOf("application/octet-stream"));
        Blob sasBlob = new StringBlob(sasMetadata, sasCode);

        Mockito.when(this.interpreterAdapter.isSupported(Mockito.eq(this.tenant), Mockito.eq("sas"), Mockito.eq("beam"))).thenReturn(true);
        Mockito.when(this.interpreterAdapter.isValid(Mockito.eq(sasCode), Mockito.eq("sas"), Mockito.eq("beam"))).thenReturn(Mono.just(true));

        Mono<Boolean> result = this.codeManager.verifyCode(this.tenant, "sas", "beam", Flux.just(sasBlob));

        assertThat(result.block()).isTrue();

        Mockito.verify(this.interpreterAdapter).isSupported(Mockito.eq(this.tenant), Mockito.eq("sas"), Mockito.eq("beam"));
        Mockito.verify(this.interpreterAdapter).isValid(Mockito.eq(sasCode), Mockito.eq("sas"), Mockito.eq("beam"));
    }

    @Test
    public void downloadCode() {

        String sasCode = "some sas code";
        BlobMetadata sasMetadata = new BlobMetadata();
        sasMetadata.setSize((long) sasCode.length());
        sasMetadata.setFilename("exec.sas");
        sasMetadata.setContentType(MimeType.valueOf("application/octet-stream"));
        Blob sasBlob = new StringBlob(sasMetadata, sasCode);

        String beamCode = "some beam code";
        BlobMetadata metadata = new BlobMetadata();
        metadata.setSize((long) beamCode.length());
        metadata.setFilename("Main.java");
        metadata.setContentType(MimeType.valueOf("application/octet-stream"));
        Blob beamBlob = new StringBlob(metadata, beamCode);

        Mockito.when(this.interpreterAdapter.isSupported(Mockito.eq(this.tenant), Mockito.eq("sas"), Mockito.eq("beam"))).thenReturn(true);
        Mockito.when(this.interpreterAdapter.isValid(Mockito.eq(sasCode), Mockito.eq("sas"), Mockito.eq("beam"))).thenReturn(Mono.just(true));
        Mockito.when(this.interpreterAdapter.translate(Mockito.eq(sasCode), Mockito.eq("sas"), Mockito.eq("beam"))).thenReturn(Mono.just(beamBlob));

        Blob result = this.codeManager.downloadCode(this.tenant, "sas", "beam", Flux.just(sasBlob)).block();

        Mono<byte[]> bytes = result.toBytes();
        assertThat(new String(bytes.block())).isEqualTo(beamCode);

        Mockito.verify(this.interpreterAdapter).isSupported(Mockito.eq(this.tenant), Mockito.eq("sas"), Mockito.eq("beam"));
        Mockito.verify(this.interpreterAdapter).isValid(Mockito.eq(sasCode), Mockito.eq("sas"), Mockito.eq("beam"));
        Mockito.verify(this.interpreterAdapter).translate(Mockito.eq(sasCode), Mockito.eq("sas"), Mockito.eq("beam"));
    }
}
