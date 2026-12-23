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
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Data
public class Graph implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The graph name.
     */
    private String name;
    /**
     * The graph version.
     */
    private String version;
    /**
     * A description.
     */
    private String description;
    /**
     * The graph owner.
     */
    private String owner;
    /**
     * The graph type.
     */
    private String type;

    /**
     * Represent the instant of the creation of this graph.
     */
    private Instant created;
    /**
     * Represent the instant when the graph has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the graph.
     */
    private Metadata metadata;

    /**
     * Possible execution modes of this graph — S3, decision 3 of the contract.
     *
     * <p>The legacy stored this information in {@code metadata.compatible_framework}: a
     * {@code framework -> boolean} map that the editor set from the response of the low-code
     * service ({@code FrameworkVisitor.frameworks_list}). Nothing declared it, so the React console
     * had to hardcode {@code ['pyspark', 'pandas']} for lack of anything better.</p>
     *
     * <p>This field is the <strong>typed projection</strong> of that same data. Storage does not
     * change: the source of truth remains {@code metadata}, which is persisted as JSON. The
     * getter derives it when the field has not been set explicitly, and the setter writes it back there,
     * so that a round trip through the API keeps the value.</p>
     */
    @Transient
    private List<String> compatibleFramework;

    /** Historical key in {@code metadata}. */
    private static final String COMPATIBLE_FRAMEWORK = "compatible_framework";

    public List<String> getCompatibleFramework() {
        if (this.compatibleFramework != null) {
            return this.compatibleFramework;
        }
        return fromMetadata(this.metadata);
    }

    public void setCompatibleFramework(List<String> compatibleFramework) {
        this.compatibleFramework = compatibleFramework;
        if (compatibleFramework != null) {
            if (this.metadata == null) {
                this.metadata = new Metadata();
            }
            this.metadata.set(COMPATIBLE_FRAMEWORK, new ArrayList<>(compatibleFramework));
        }
    }

    /**
     * Two shapes have circulated and both must be readable:
     * <ul>
     *   <li>the legacy map, {@code {"pyspark": true, "flink": false}} — only the true ones
     *       are kept, which is what {@code job-new.component.ts} did;</li>
     *   <li>the low-code service list, {@code ["pyspark", "pandas"]}.</li>
     * </ul>
     * {@code null} if the key is absent: the field then disappears from the response, it does not become
     * an empty array that would suggest "no possible mode".
     */
    static List<String> fromMetadata(Metadata metadata) {
        if (metadata == null) {
            return null;
        }
        Object raw = metadata.any().get(COMPATIBLE_FRAMEWORK);
        if (raw == null) {
            return null;
        }
        List<String> frameworks = new ArrayList<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value))) {
                    frameworks.add(String.valueOf(key));
                }
            });
        } else if (raw instanceof Iterable<?> iterable) {
            iterable.forEach(value -> {
                if (value != null) {
                    frameworks.add(String.valueOf(value));
                }
            });
        } else {
            frameworks.add(String.valueOf(raw));
        }
        Collections.sort(frameworks);
        return frameworks;
    }

    @Transient
    public boolean isNew() {
        return true;
    }

}
