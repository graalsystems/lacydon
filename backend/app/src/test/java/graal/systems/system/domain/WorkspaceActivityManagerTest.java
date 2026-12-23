// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Debt 58 (2026-10-06): a workspace's activity is written at most once per window and per workspace. */
class WorkspaceActivityManagerTest {

    private static final Instant T0 = Instant.parse("2026-10-06T08:00:00Z");
    private final AtomicReference<Instant> now = new AtomicReference<>(T0);
    private WorkspaceRepositoryAdapter repository;
    private WorkspaceActivityManager activity;

    @BeforeEach
    void setUp() {
        this.repository = Mockito.mock(WorkspaceRepositoryAdapter.class);
        Mockito.when(this.repository.touchWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        this.activity = new WorkspaceActivityManager(this.repository, this.now::get, Duration.ofMinutes(1));
    }

    @Test
    @DisplayName("a hundred requests within the minute: ONE write; once the minute has passed, a second one")
    void oneWritePerWindow() {
        for (int i = 0; i < 100; i++) {
            this.activity.touch("t-a", "ws-1").block();
            this.now.set(T0.plusMillis(500L * i / 100));
        }
        Mockito.verify(this.repository, Mockito.times(1)).touchWorkspace("t-a", "ws-1", T0);

        this.now.set(T0.plusSeconds(59));
        this.activity.touch("t-a", "ws-1").block();
        Mockito.verify(this.repository, Mockito.times(1)).touchWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());

        this.now.set(T0.plusSeconds(60));
        this.activity.touch("t-a", "ws-1").block();
        Mockito.verify(this.repository).touchWorkspace("t-a", "ws-1", T0.plusSeconds(60));
    }

    @Test
    @DisplayName("the window is PER workspace and per tenant: another workspace is written immediately")
    void theWindowIsPerWorkspace() {
        this.activity.touch("t-a", "ws-1").block();
        this.activity.touch("t-a", "ws-2").block();
        this.activity.touch("t-b", "ws-1").block();
        Mockito.verify(this.repository).touchWorkspace("t-a", "ws-1", T0);
        Mockito.verify(this.repository).touchWorkspace("t-a", "ws-2", T0);
        Mockito.verify(this.repository).touchWorkspace("t-b", "ws-1", T0);
    }

    @Test
    @DisplayName("a failed write does not propagate to the relay")
    void aFailedWriteIsSwallowed() {
        Mockito.when(this.repository.touchWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.error(new IllegalStateException("base unavailable")));
        assertThat(this.activity.touch("t-a", "ws-1").blockOptional()).isEmpty();
    }
}
