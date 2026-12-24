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

import graal.systems.core.Metadata;
import graal.systems.core.Target;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
public class Device implements Serializable, WithTargetAndMetadata, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The device type.
     */
    private String type;
    /**
     * A name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;

    private Map<String, String> labels = new HashMap<>();
    private Map<String, String> properties = new HashMap<>();

    private Target target;

    private PublicKey publicKey;
    private PrivateKey privateKey;

    private List<String> allowedInstanceTypes;

    /**
     * Can the device receive the Secret of a run (job identity, ADR 0025)? False by default;
     * set by the PLATFORM administrator only, never by the device or by a member of the
     * tenant (ADR 0027, security review of 2026-10-01 point 3).
     */
    private boolean trusted;
    /**
     * {@code agent} mode (ADR 0085): online according to the last signed {@code presence} received from the
     * device; {@code null} for a {@code kubeconfig} device, which emits none. Written by the
     * platform only (event consumer), never by a PATCH.
     */
    private Boolean online;
    /** The instant (platform side) of the last {@code presence} received; {@code agent} mode only. */
    private Instant lastSeen;
    /** The version of the edge agent, declared at enrollment then by each {@code presence}. */
    private String agentVersion;
    /**
     * The device logical location, ex: Helsinki DC3, GRA1 DC3, Geneva CH-GVA-2...
     */
    private String location;
    /**
     * The device country location, ex: fr, ch...
     */
    private String country;
    /**
     * Represent the instant of the creation of this device.
     */
    private Instant created;
    /**
     * Represent the instant when the device has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the device.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

    /** The kubeconfig mode (ADR 0027, push to the device's apiserver), the one from before agent mode. */
    public static final String KUBECONFIG = "kubeconfig";

    /**
     * The target mode (ADR 0085, lot E4), read-only in the public view: {@code agent} or
     * {@code kubeconfig}. Computed from {@code target.mode}, never stored separately.
     */
    @Transient
    public String getMode() {
        return DeviceModes.isAgent(this.target) ? DeviceModes.AGENT : KUBECONFIG;
    }

}
