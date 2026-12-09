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
     * Le device peut-il recevoir le Secret d'un run (identité du job, ADR 0025) ? Faux par défaut ;
     * posé par l'administrateur de la PLATEFORME seulement, jamais par le device ni par un membre du
     * locataire (ADR 0027, revue sécurité du 2026-10-01 point 3).
     */
    private boolean trusted;
    /**
     * Mode {@code agent} (ADR 0085) : en ligne d'après la dernière {@code presence} signée reçue du
     * device ; {@code null} pour un device {@code kubeconfig}, qui n'en émet pas. Écrit par la
     * plateforme seule (consommateur des événements), jamais par un PATCH.
     */
    private Boolean online;
    /** L'instant (côté plateforme) de la dernière {@code presence} reçue ; mode {@code agent} seulement. */
    private Instant lastSeen;
    /** La version de l'agent edge, déclarée à l'enrôlement puis par chaque {@code presence}. */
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

    /** Le mode kubeconfig (ADR 0027, push vers l'apiserver du device), celui d'avant le mode agent. */
    public static final String KUBECONFIG = "kubeconfig";

    /**
     * Le mode de cible (ADR 0085, lot E4), en lecture seule dans la vue publique : {@code agent} ou
     * {@code kubeconfig}. Calculé depuis {@code target.mode}, jamais stocké à part.
     */
    @Transient
    public String getMode() {
        return DeviceModes.isAgent(this.target) ? DeviceModes.AGENT : KUBECONFIG;
    }

}
