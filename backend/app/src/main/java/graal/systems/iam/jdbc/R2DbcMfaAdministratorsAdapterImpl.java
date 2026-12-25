package graal.systems.iam.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.adapter.MfaAdministratorsAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/**
 * F8.8 (2026-10-11): the Tenant Administrators (role {@code 0000-0000-0000-0001} on the tenant),
 * directly or through a group they are members of, and their Keycloak account.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcMfaAdministratorsAdapterImpl implements MfaAdministratorsAdapter {

    static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";

    private final DatabaseClient databaseClient;

    @Override
    public Flux<String> findAdministratorAccounts(Tenant tenant) {
        return this.databaseClient.sql("""
                        select distinct u.remote_user_id from s_iam."user" u
                        where u.tenant_id = :tenant_id and u.remote_user_id is not null and (
                          exists (select 1 from s_iam.active_role_assignment ra
                                  where ra.tenant_id = :tenant_id and ra.role_id = :role and ra.principal_type = 'user'
                                    and ra.principal_id = u.id and ra.resource_type = 'tenant' and ra.resource_id = :tenant_id)
                          or exists (select 1 from s_iam.active_role_assignment ra join s_iam.group_member gm on gm.group_id = ra.principal_id
                                  where ra.tenant_id = :tenant_id and ra.role_id = :role and ra.principal_type = 'group'
                                    and gm.user_id = u.id and ra.resource_type = 'tenant' and ra.resource_id = :tenant_id))
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("role", TENANT_ADMINISTRATOR)
                .map((row, meta) -> row.get("remote_user_id", String.class))
                .all();
    }
}
