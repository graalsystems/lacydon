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
 * A Pulsar program (registry §0, {@code pulsar} type): graal starts a STANDALONE Pulsar in the
 * run's pod (broker, BookKeeper and metadata in one process, data under {@code /tmp}), creates
 * the requested {@code topics}, runs the user's jar with {@code PULSAR_SERVICE_URL} and
 * {@code PULSAR_ADMIN_URL}, then stops the broker. Nothing survives the run.
 *
 * <p>Not to be confused with {@link PulsarOptions}, the MANAGED stream (durable StatefulSet).</p>
 */
@Getter
@Setter
public class PulsarJobOptions extends JvmOptions {
    /** Topics created before the program (short name {@code public/default/<name>} or {@code persistent://…} URL). */
    private List<String> topics;

    private static final Pattern SHORT = Pattern.compile("[A-Za-z0-9_.=-]{1,200}");
    private static final Pattern FULL = Pattern.compile(
            "(persistent|non-persistent)://[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.=-]{1,200}");

    /**
     * The topics as full URLs: a short name becomes {@code persistent://public/default/<name>}. A name
     * outside these two shapes raises {@link IllegalArgumentException} (400 at job creation).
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
                throw new IllegalArgumentException("topics: '" + t + "' is neither a short name nor a persistent://tenant/namespace/topic URL");
            }
        }
        return normalized;
    }
}
