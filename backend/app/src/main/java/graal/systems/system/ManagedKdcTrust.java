package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.time.Instant;

/**
 * A cross-realm trust of a managed KDC (lot KG3, ADR 0114): the KDC accepts the principals of {@code partnerRealm} (the
 * Active Directory of the tenant) for the services of its realm — the key {@code krbtgt/<REALM>@<PARTNER>}, AES only,
 * DERIVED from the root key ({@link KdcKeys#trustPassword}): nothing is sealed, the KDC stays stateless. Direction
 * {@value #IN} only: the other one is refused (501) — measured: Samba AD 4.20.6 refuses any referral of an MIT realm.
 *
 * <p>The kvno of a partner is never reused (a deleted trust is RETIRED, a new one takes the next kvno): deleting then
 * creating a trust again never gives back a password that was revoked. {@code previousKvno}: the key kept after a rotation
 * (keep_previous), so the AD keeps working until its administrator sets the new password.</p>
 */
@Data
public class ManagedKdcTrust {

    public static final String IN = "in";
    /** The most trusts a KDC holds (the image refuses a sixth). */
    public static final int MAX_TRUSTS = 5;

    private String id;
    private String kdcId;
    private String tenantId;
    private String partnerRealm;
    private String direction = IN;
    private int kvno = 1;
    private Integer previousKvno;
    private Instant created;
    private Instant updated;
    private Instant retired;
    /** The realm of the KDC, for a response; not persisted. */
    private String realm;

    /** {@code PARTNER:in:kvno} or {@code PARTNER:in:kvno:previous}: one entry of {@code GRAAL_KDC_TRUSTS}. */
    public String entry() {
        return this.partnerRealm + ":" + IN + ":" + this.kvno + (this.previousKvno == null ? "" : ":" + this.previousKvno);
    }
}
