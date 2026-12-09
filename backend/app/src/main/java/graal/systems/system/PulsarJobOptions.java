package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Un programme Pulsar (registre §0, type {@code pulsar}) : graal démarre un Pulsar STANDALONE dans le
 * pod du run (broker, BookKeeper et métadonnées dans un processus, données sous {@code /tmp}), crée
 * les {@code topics} demandés, lance le jar de l'utilisateur avec {@code PULSAR_SERVICE_URL} et
 * {@code PULSAR_ADMIN_URL}, puis arrête le broker. Rien ne survit au run.
 *
 * <p>À ne pas confondre avec {@link PulsarOptions}, le flux GÉRÉ (StatefulSet durable).</p>
 */
@Getter
@Setter
public class PulsarJobOptions extends JvmOptions {
    /** Sujets créés avant le programme (nom court {@code public/default/<nom>} ou URL {@code persistent://…}). */
    private List<String> topics;

    private static final Pattern SHORT = Pattern.compile("[A-Za-z0-9_.=-]{1,200}");
    private static final Pattern FULL = Pattern.compile(
            "(persistent|non-persistent)://[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.=-]{1,200}");

    /**
     * Les sujets en URL complète : un nom court devient {@code persistent://public/default/<nom>}. Un nom
     * hors de ces deux formes lève {@link IllegalArgumentException} (400 à la création du job).
     */
    public static List<String> normalizedTopics(List<String> topics) {
        List<String> normalized = new ArrayList<>();
        if (topics == null) {
            return normalized;
        }
        for (String topic : topics) {
            String t = topic == null ? "" : topic.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (FULL.matcher(t).matches()) {
                normalized.add(t);
            } else if (SHORT.matcher(t).matches()) {
                normalized.add("persistent://public/default/" + t);
            } else {
                throw new IllegalArgumentException("topics : « " + t + " » n'est ni un nom court ni une URL persistent://tenant/namespace/sujet");
            }
        }
        return normalized;
    }
}
