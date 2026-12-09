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
 * Le nom de type JSON d'un objet polymorphe du domaine ({@code Options}, {@code Task}...) : la
 * valeur de son {@code @JsonTypeName}, porte par le mixin que {@link CoreJacksonConfigurer}
 * enregistre — {@code "spark"}, {@code "database-migration"}, {@code "job"}. C'est le nom que
 * l'API expose dans le champ {@code type} et que la base stocke.
 *
 * <p>Il sert de <strong>discriminant</strong> aux gabarits FreeMarker, a la place du nom de classe
 * Java qu'ils comparaient ({@code job.options.class.name == "graal.systems.system.SparkOptions"}) :
 * un nom de classe change avec le paquet, et un renommage de paquet que le compilateur accepte
 * rendait alors chaque comparaison fausse sans le moindre bruit. Le nom JSON, lui, est un contrat.</p>
 *
 * <p>Resolution : la classe puis ses ancetres, comme Jackson (qui herite les annotations des
 * surclasses et de leurs mixins) ; sur chacune, l'annotation du mixin, puis celle de la classe.
 * Aucun nom n'est jamais DEDUIT du nom de classe : un type sans nom est une erreur franche.</p>
 */
public final class JsonTypeNames {

    /**
     * Les types que les gabarits nomment mais que {@link CoreJacksonConfigurer} ne connait pas : ni
     * mixin, ni sous-type enregistre, donc ni creables par l'API ni serialisables sous un nom. Leur
     * nom est pose ICI, explicitement, plutot que deduit du nom de classe — ce qui referait
     * dependre le discriminant du nommage Java. Leur donner un mixin changerait leur JSON : hors de
     * propos d'un filet de renommage.
     */
    private static final Map<Class<?>, String> UNREGISTERED = Map.of(
            AirflowOptions.class, "airflow",
            JupyterOptions.class, "jupyter"
    );

    private static final MixInResolver MIXINS = mixins();

    private JsonTypeNames() {
    }

    /**
     * @return le nom JSON du type de {@code value}
     * @throws IllegalArgumentException si ni la classe ni ses ancetres n'en portent
     */
    public static String of(Object value) {
        Objects.requireNonNull(value, "pas de nom de type pour null");
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            String name = declared(type);
            if (name != null) {
                return name;
            }
        }
        throw new IllegalArgumentException("Aucun @JsonTypeName pour " + value.getClass().getName()
                + " : ajouter son mixin a CoreJacksonConfigurer (ou, a defaut, a JsonTypeNames.UNREGISTERED).");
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
