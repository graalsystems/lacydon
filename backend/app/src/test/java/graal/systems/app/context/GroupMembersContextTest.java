/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */
package graal.systems.app.context;

import graal.systems.core.Group;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.port.GroupManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The members of a large group, on the real database, read inside the transaction of a caller: one connection for everything. */
class GroupMembersContextTest extends FullContextTest {

    private static final String A = FullContext.TENANT_A;
    private static final String B = FullContext.TENANT_B;
    private static final int MEMBERS = 1_100;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        FullContext.sql(
                "insert into s_iam.\"group\"(id, tenant_id, name, locked, created, updated) values "
                        + "('gm-group', '" + A + "', 'gm-group', false, timestamp '2026-01-01', timestamp '2026-01-01')",
                "insert into s_iam.\"user\"(id, tenant_id, username, password, email, locked, created, updated) "
                        + "select 'gm-user-' || i, '" + A + "', 'gm-user-' || i, 'gm-never-returned', 'gm-' || i || '@graal.test', false, timestamp '2026-01-01', timestamp '2026-01-01' from generate_series(1, " + MEMBERS + ") i",
                "insert into s_iam.\"user\"(id, tenant_id, username, password, email, locked, created, updated) values "
                        + "('gm-user-foreign', '" + B + "', 'gm-user-foreign', 'gm-never-returned', 'gm-f@graal.test', false, timestamp '2026-01-01', timestamp '2026-01-01')",
                // The last to join is the first user: the order is that of the memberships, not that of the ids.
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) "
                        + "select '" + A + "', 'gm-group', 'gm-user-' || i, timestamp '2026-01-01' + (" + MEMBERS + " - i) * interval '1 second' from generate_series(1, " + MEMBERS + ") i");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.group_member where group_id like 'gm-%'",
                "delete from s_iam.\"group\" where id like 'gm-%'",
                "delete from s_iam.\"user\" where id like 'gm-%'");
    }

    @Test
    @Timeout(60)
    @DisplayName("a transaction reads the members of a group of 1 100 people, in the order they joined")
    void aTransactionReadsALargeGroup() {
        Tenant tenant = new Tenant();
        tenant.setId(A);
        Group group = new Group();
        group.setId("gm-group");
        TransactionalOperator transaction = TransactionalOperator.create(this.context.getBean(ReactiveTransactionManager.class));

        List<User> members = SystemAuthentications.runAsSystem(
                transaction.transactional(this.context.getBean(GroupManagerInputPort.class).findMembers(tenant, group).collectList()), A, "")
                .block(Duration.ofSeconds(40));

        assertThat(members).extracting(User::getId)
                .containsExactlyElementsOf(IntStream.iterate(MEMBERS, i -> i > 0, i -> i - 1).mapToObj(i -> "gm-user-" + i).toList());
        assertThat(members).extracting(User::getPassword).doesNotContain("gm-never-returned");
    }
}
