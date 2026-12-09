package graal.systems.core;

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

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.io.Serializable;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@ToString
@EqualsAndHashCode
public class Metadata implements Serializable {

    private Map<String, Object> others = new HashMap<>();

    /**
     * Cles dont la valeur est un SECRET (ADR 0015) : chiffree en base, ouverte en clair pour le
     * domaine, et jamais rendue par l'API.
     *
     * <p>Ce marquage est <strong>transitoire</strong> : il n'est ni serialise en JSON (donc jamais
     * ecrit en base ni rendu par l'API), ni compare par {@code equals}. Il est pose par le magasin
     * de secrets quand il scelle une valeur ({@code TenantSecretStore#sealInto}) et par le
     * registre quand il ouvre une valeur scellee a la lecture. Il ne survit pas a un aller-retour
     * JSON (un {@code PATCH} passe par la), et c'est pour cela que le registre relit AUSSI la
     * ligne en base avant d'ecrire : la base sait quelles cles etaient scellees.</p>
     */
    @JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private transient Set<String> secretKeys;

    @JsonAnyGetter
    public Map<String, Object> any() {
        return others;
    }

    @JsonAnySetter
    public void set(String name, Object value) {
        others.put(name, value);
    }

    public boolean hasUnknowProperties() {
        return !others.isEmpty();
    }

    /** Marque {@code key} comme secrete (voir {@link #secretKeys}). */
    public void markSecret(String key) {
        if (this.secretKeys == null) {
            this.secretKeys = new LinkedHashSet<>();
        }
        this.secretKeys.add(key);
    }

    /** Vrai si {@code key} a ete marquee secrete sur CET objet. */
    @JsonIgnore
    public boolean isSecret(String key) {
        return this.secretKeys != null && this.secretKeys.contains(key);
    }

    /** Les cles marquees secretes sur cet objet (vide, jamais {@code null}). Lecture seule. */
    @JsonIgnore
    public Set<String> secretKeys() {
        return this.secretKeys == null ? Collections.emptySet() : Collections.unmodifiableSet(this.secretKeys);
    }
}
