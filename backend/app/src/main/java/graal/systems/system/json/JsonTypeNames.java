package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonTypeName;
import graal.systems.system.AirflowOptions;
import graal.systems.system.JupyterOptions;
import tools.jackson.databind.introspect.MixInResolver;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Objects;

/**
 * The JSON type name of a polymorphic domain object ({@code Options}, {@code Task}...): the
 * value of its {@code @JsonTypeName}, carried by the mixin that {@link CoreJacksonConfigurer}
 * registers — {@code "spark"}, {@code "database-migration"}, {@code "job"}. It is the name that
 * the API exposes in the {@code type} field and that the database stores.
 *
 * <p>It serves as <strong>discriminant</strong> for the FreeMarker templates, in place of the Java class
 * name they used to compare ({@code job.options.class.name == "graal.systems.system.SparkOptions"}):
 * a class name changes with the package, and a package rename that the compiler accepts
 * then made every comparison false without the slightest noise. The JSON name, however, is a contract.</p>
 *
 * <p>Resolution: the class then its ancestors, like Jackson (which inherits the annotations of
 * superclasses and their mixins); on each, the mixin's annotation, then the class's.
 * No name is ever INFERRED from the class name: a type without a name is an outright error.</p>
 */
public final class JsonTypeNames {

    /**
     * The types that the templates name but that {@link CoreJacksonConfigurer} does not know: neither
     * mixin nor registered subtype, hence neither creatable through the API nor serializable under a name. Their
     * name is set HERE, explicitly, rather than inferred from the class name — which would make the
     * discriminant depend on Java naming again. Giving them a mixin would change their JSON: out of
     * scope for a renaming safety net.
     */
    private static final Map<Class<?>, String> UNREGISTERED = Map.of(
            AirflowOptions.class, "airflow",
            JupyterOptions.class, "jupyter"
    );

    private static final MixInResolver MIXINS = mixins();

    private JsonTypeNames() {
    }

    /**
     * @return the JSON name of the type of {@code value}
     * @throws IllegalArgumentException if neither the class nor its ancestors carry one
     */
    public static String of(Object value) {
        Objects.requireNonNull(value, "no type name for null");
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            String name = declared(type);
            if (name != null) {
                return name;
            }
        }
        throw new IllegalArgumentException("No @JsonTypeName for " + value.getClass().getName()
                + ": add its mixin to CoreJacksonConfigurer (or, failing that, to JsonTypeNames.UNREGISTERED).");
    }

    private static String declared(Class<?> type) {
        Class<?> mixin = MIXINS.findMixInClassFor(type);
        JsonTypeName annotation = mixin != null ? mixin.getAnnotation(JsonTypeName.class) : null;
        if (annotation == null) {
            annotation = type.getAnnotation(JsonTypeName.class);
        }
        if (annotation != null && !annotation.value().isEmpty()) {
            return annotation.value();
        }
        return UNREGISTERED.get(type);
    }

    private static MixInResolver mixins() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build().serializationConfig();
    }
}
