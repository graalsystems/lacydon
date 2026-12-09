package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** La validation d'un job {@code kafka-mirror} (ADR 0105, lot H10), à l'écriture. */
public final class KafkaMirror {

    public static final int MAX_TOPICS = 50;
    public static final int DEFAULT_DURATION = 3600;
    public static final int MAX_DURATION = 7 * 24 * 3600;
    /** Les caractères d'un nom de sujet Kafka, plus ceux d'une expression régulière simple. Rien qui sorte d'un .properties. */
    private static final Pattern TOPIC = Pattern.compile("[A-Za-z0-9._\\-*+?^$()\\[\\]|\\\\]{1,249}");
    private static final Pattern ENV = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private KafkaMirror() {
    }

    public static void normalize(Job job) {
        if (job == null || !(job.getOptions() instanceof KafkaMirrorOptions options)) {
            return;
        }
        if (options.isGpu()) {
            throw invalid("GPU unavailable for the kafka-mirror runtime");
        }
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            throw invalid("docker_image: kafka-mirror runs the kafka image of the platform");
        }
        for (String id : new String[]{options.getSourceStreamId(), options.getTargetStreamId()}) {
            if (id == null || !ID.matcher(id.strip()).matches()) {
                throw invalid("source_stream_id, target_stream_id: ids of streams of the tenant");
            }
        }
        options.setSourceStreamId(options.getSourceStreamId().strip());
        options.setTargetStreamId(options.getTargetStreamId().strip());
        if (options.getSourceStreamId().equals(options.getTargetStreamId())) {
            throw invalid("source_stream_id, target_stream_id: two different streams");
        }
        options.setTopics(topics(options.getTopics()));
        for (String env : new String[]{options.getSourcePasswordEnv(), options.getTargetPasswordEnv()}) {
            if (StringUtils.isNotBlank(env) && !ENV.matcher(env.strip()).matches()) {
                throw invalid("source_password_env, target_password_env: the name of a secret of the job");
            }
        }
        Integer duration = options.getDurationSeconds();
        if (duration != null && (duration < 60 || duration > MAX_DURATION)) {
            throw invalid("duration_seconds: from 60 to " + MAX_DURATION);
        }
    }

    public static List<String> topics(List<String> raw) {
        List<String> out = new ArrayList<>(new LinkedHashSet<>(raw == null ? List.of() : raw.stream().map(StringUtils::trimToEmpty).toList()));
        if (out.isEmpty() || out.size() > MAX_TOPICS) {
            throw invalid("topics: 1 to " + MAX_TOPICS + " topic names or regular expressions");
        }
        for (String topic : out) {
            if (!TOPIC.matcher(topic).matches()) {
                throw invalid("topics: [A-Za-z0-9._-] and the regular expression characters * + ? ^ $ ( ) [ ] | \\");
            }
            try {
                Pattern.compile(topic);
            } catch (PatternSyntaxException e) {
                throw invalid("topics: " + topic + " is not a regular expression");
            }
        }
        return out;
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
