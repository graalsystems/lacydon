package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableDirectory;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeAccessListener;
import graal.systems.core.extension.LakeAccessPolicy;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTable;
import graal.systems.system.LakeSession;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.domain.LakeAccessManager;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.apache.iceberg.exceptions.NoSuchTableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * The files and the real access rules, on a table the engine has dropped and the catalog remembers. A client that creates a
 * table if it does not exist asks for it first: it must hear "no such table" from the catalog behind, not a failure.
 */
class LakeFilesDroppedTableTest {

    private static final String ROOT = "s3://b/t_acme/";
    /** Where the dropped table kept its files. */
    private static final String LEFT = ROOT + "left/";

    private final Tenant tenant = new Tenant();
    private final LakeFiles.Caller run = new LakeFiles.Caller(this.tenant, ROOT,
            new LakeSession(LakeSession.Use.READ, LakeSession.Principal.CLIENT, "identity-1"), "run-1");
    /** May the run write the lake? */
    private static final Mono<Boolean> YES = Mono.just(true);
    private static final Mono<Boolean> NO = Mono.just(false);
    private final StaticListableBeanFactory beans = new StaticListableBeanFactory();
    private final LakeCatalogAdapter catalog = Mockito.mock(LakeCatalogAdapter.class);
    private LakeFiles files;

    @BeforeEach
    void theCatalogRemembersOneDroppedTable() {
        this.tenant.setId("acme");
        TableEngine dropped = new TableEngine("iceberg", "t_acme", "dropped");
        LakeTable remembered = new LakeTable("table-1", dropped, List.of(new LakeColumn("salary", "double", "confidential", true)));
        Mockito.when(this.catalog.describe(any(), any())).thenAnswer(i -> dropped.equals(i.getArgument(1)) ? Mono.just(remembered) : Mono.empty());
        Mockito.when(this.catalog.refresh(any(), any())).thenAnswer(i -> dropped.equals(i.getArgument(1)) ? Mono.just(remembered) : Mono.empty());
        Mockito.when(this.catalog.sharing(any(), any(), any())).thenAnswer(i -> i.<String>getArgument(2).startsWith(LEFT)
                && !dropped.equals(i.getArgument(1)) ? Flux.just(new TableDirectory(dropped, LEFT)) : Flux.empty());
        this.beans.addBean("catalog", this.catalog);
        LakeAccessManager rules = new LakeAccessManager(this.beans.getBeanProvider(LakeCatalogAdapter.class),
                this.beans.getBeanProvider(LakeAccessPolicy.class), this.beans.getBeanProvider(LakeAccessListener.class));
        this.files = new LakeFiles(() -> rules, () -> this.catalog, "iceberg");
    }

    private void hides(Map<String, String> masks) {
        this.beans.addBean("policy", (LakeAccessPolicy) (reader, table) -> Mono.just(new LakeRestrictions(List.of(), masks)));
    }

    @Test
    @DisplayName("nothing hidden in it: the load goes on, and the catalog behind says there is no such table")
    void nothingHidden() {
        hides(Map.of());
        StepVerifier.create(this.files.exists(this.run, "dropped").then(this.files.open(this.run, "dropped"))).verifyComplete();
        StepVerifier.create(this.files.create(this.run, "dropped", true)).verifyComplete();
        StepVerifier.create(this.files.create(this.run, "left", true)).verifyComplete();
        StepVerifier.create(this.files.openFile(this.run, LEFT + "data/x.parquet", NO)).verifyComplete();
        StepVerifier.create(this.files.list(this.run, LEFT)).verifyComplete();
    }

    @Test
    @DisplayName("a column of it was hidden: neither loaded nor created again, its files could still be there")
    void aHiddenColumn() {
        hides(Map.of("salary", "NULL"));
        StepVerifier.create(this.files.open(this.run, "dropped")).verifyError(ForbiddenException.class);
        StepVerifier.create(this.files.create(this.run, "dropped", true)).verifyError(ForbiddenException.class);
        // Nor what it left, under the name of another table.
        StepVerifier.create(this.files.create(this.run, "left", true)).verifyErrorSatisfies(e -> assertThat(e)
                .isInstanceOf(ForbiddenException.class).hasMessageContaining("dropped keeps, or kept until it was dropped, files in the directory of left"));
        StepVerifier.create(this.files.openFile(this.run, LEFT + "data/x.parquet", YES)).verifyError(ForbiddenException.class);
        StepVerifier.create(this.files.list(this.run, LEFT)).verifyError(ForbiddenException.class);
    }

    @Test
    @DisplayName("a name the catalog knows, open itself: not created again where a hidden table left its files")
    void aKnownNameOverWhatAnotherLeft() {
        TableEngine left = new TableEngine("iceberg", "t_acme", "left");
        LakeTable open = new LakeTable("table-2", left, List.of(new LakeColumn("city", "varchar", null, true)));
        Mockito.when(this.catalog.describe(any(), eq(left))).thenReturn(Mono.just(open));
        Mockito.when(this.catalog.refresh(any(), eq(left))).thenReturn(Mono.just(open));
        this.beans.addBean("policy", (LakeAccessPolicy) (reader, table) -> Mono.just("dropped".equals(table.engine().name())
                ? new LakeRestrictions(List.of(), Map.of("salary", "NULL")) : LakeRestrictions.NONE));
        for (boolean record : List.of(true, false)) {
            StepVerifier.create(this.files.create(this.run, "left", record)).verifyErrorSatisfies(e -> assertThat(e)
                    .isInstanceOf(ForbiddenException.class).hasMessageContaining("dropped keeps, or kept until it was dropped"));
        }
    }

    @Test
    @DisplayName("a name nobody has ever known: no such table, and it can be created")
    void aNewName() {
        hides(Map.of("salary", "NULL"));
        StepVerifier.create(this.files.exists(this.run, "fresh")).verifyError(NoSuchTableException.class);
        StepVerifier.create(this.files.create(this.run, "fresh", true)).verifyComplete();
    }
}
