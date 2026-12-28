package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ReadableRowsTest {

    private final Tenant tenant = new Tenant();
    private final RbacService rbac = Mockito.mock(RbacService.class);

    private void granted(String type, String permission, GrantedResources resources) {
        Mockito.when(this.rbac.grantedResources(this.tenant, type, permission)).thenReturn(Mono.just(resources));
    }

    private ReadableRows jobs() {
        return ReadableRows.ask(this.rbac, this.tenant, "job", "/job/read", "/job/read").block();
    }

    @Test
    @DisplayName("a right on the organization, met by either question, opens every row")
    void everything() {
        granted("job", "/job/read", GrantedResources.ALL);
        assertThat(jobs()).isEqualTo(ReadableRows.ALL);
        granted("job", "/job/read", GrantedResources.NONE);
        granted("project", "/job/read", GrantedResources.ALL);
        assertThat(jobs()).isEqualTo(ReadableRows.ALL);
        assertThat(ReadableRows.ALL.isEmpty()).isFalse();
        assertThat(ReadableRows.ALL.covers("any", null)).isTrue();
    }

    @Test
    @DisplayName("rows named by their id and rows of the named projects")
    void idsAndProjects() {
        granted("job", "/job/read", GrantedResources.of(List.of("j1")));
        granted("project", "/job/read", GrantedResources.of(List.of("p1")));
        ReadableRows readable = jobs();
        assertThat(readable).isEqualTo(new ReadableRows(false, Set.of("j1"), Set.of("p1")));
        assertThat(readable.isEmpty()).isFalse();
        assertThat(readable.covers("j1", "p2")).isTrue();
        assertThat(readable.covers("j2", "p1")).isTrue();
        assertThat(readable.covers("j2", "p2")).isFalse();
        assertThat(readable.covers("j2", null)).isFalse();
    }

    @Test
    @DisplayName("a thing without a project is asked about once")
    void ids() {
        granted("device", "/device/read", GrantedResources.of(List.of("d1")));
        assertThat(ReadableRows.ask(this.rbac, this.tenant, "device", "/device/read").block())
                .isEqualTo(new ReadableRows(false, Set.of("d1"), Set.of()));
        Mockito.verify(this.rbac).grantedResources(this.tenant, "device", "/device/read");
        Mockito.verifyNoMoreInteractions(this.rbac);
    }

    @Test
    @DisplayName("nothing granted, or nobody to ask about: no row")
    void nothing() {
        granted("job", "/job/read", GrantedResources.NONE);
        granted("project", "/job/read", GrantedResources.NONE);
        assertThat(jobs().isEmpty()).isTrue();
        Mockito.when(this.rbac.grantedResources(this.tenant, "job", "/job/read")).thenReturn(Mono.empty());
        assertThat(jobs()).isEqualTo(ReadableRows.NONE);
    }
}
