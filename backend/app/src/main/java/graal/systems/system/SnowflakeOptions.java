package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * A Snowflake warehouse (ADR 0094, 2026-10-27). Additions to the contract, all {@code NON_EMPTY}:
 * <ul>
 *   <li>{@code account} — the account identifier ({@code orgname-accountname}, or the locator
 *       {@code xy12345.eu-west-1}): the host is derived from it ({@code <account>.snowflakecomputing.com})
 *       when {@code host} is absent. An explicit {@code host} must stay under {@code snowflakecomputing.com}
 *       or {@code snowflakecomputing.cn} (PrivateLink included);</li>
 *   <li>{@code warehouse} — the COMPUTE warehouse (virtual warehouse); {@code role} — the session role;</li>
 *   <li>{@code authentication} — {@code password} (default) or {@code key_pair}: the warehouse secret
 *       ({@code password} in the contract) then carries the PKCS#8 private key in PEM, unencrypted (it is
 *       sealed in the tenant's vault, ADR 0015).</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class SnowflakeOptions extends ExternalDataWarehouseOptions {

    public static final String AUTH_PASSWORD = "password";
    public static final String AUTH_KEY_PAIR = "key_pair";

    private String account;
    private String warehouse;
    private String role;
    private String authentication;
}
