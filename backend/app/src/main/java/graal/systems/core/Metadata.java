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
     * Keys whose value is a SECRET (ADR 0015): encrypted in the database, opened in clear text for the
     * domain, and never returned by the API.
     *
     * <p>This marking is <strong>transient</strong>: it is neither serialized to JSON (hence never
     * written to the database or returned by the API), nor compared by {@code equals}. It is set by the secret
     * store when it seals a value ({@code TenantSecretStore#sealInto}) and by the
     * registry when it opens a sealed value on read. It does not survive a JSON
     * round trip (a {@code PATCH} goes through one), and this is why the registry ALSO re-reads the
     * row in the database before writing: the database knows which keys were sealed.</p>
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

    /** Marks {@code key} as secret (see {@link #secretKeys}). */
    public void markSecret(String key) {
        if (this.secretKeys == null) {
            this.secretKeys = new LinkedHashSet<>();
        }
        this.secretKeys.add(key);
    }

    /** True if {@code key} has been marked secret on THIS object. */
    @JsonIgnore
    public boolean isSecret(String key) {
        return this.secretKeys != null && this.secretKeys.contains(key);
    }

    /** The keys marked secret on this object (empty, never {@code null}). Read-only. */
    @JsonIgnore
    public Set<String> secretKeys() {
        return this.secretKeys == null ? Collections.emptySet() : Collections.unmodifiableSet(this.secretKeys);
    }
}
