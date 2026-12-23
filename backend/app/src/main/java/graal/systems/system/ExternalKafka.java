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
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** The validation of an attached external Kafka (ADR 0105, lot H10), at creation and on PATCH of the stream. */
public final class ExternalKafka {

    public static final Set<String> PROTOCOLS = Set.of("PLAINTEXT", "SSL", "SASL_PLAINTEXT", "SASL_SSL");
    public static final Set<String> MECHANISMS = Set.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512");
    public static final int MAX_BROKERS = 30;
    private static final Pattern HOST_PORT = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?:[0-9]{1,5}");
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9._@+=-]{1,256}");

    private ExternalKafka() {
    }

    /** Normalizes the options (protocol in uppercase, brokers deduplicated); 400 {@code STREAM_INVALID} otherwise. */
    public static void normalize(ExternalKafkaOptions options) {
        List<String> brokers = options.getBootstrapServers() == null ? List.of() : options.getBootstrapServers();
        Set<String> clean = new LinkedHashSet<>();
        for (String b : brokers) {
            String broker = StringUtils.trimToEmpty(b);
            if (!HOST_PORT.matcher(broker).matches() || !validPort(broker.substring(broker.lastIndexOf(':') + 1))) {
                throw invalid("bootstrap_servers: host:port expected, got " + StringUtils.abbreviate(broker, 80));
            }
            clean.add(broker.toLowerCase(Locale.ROOT));
        }
        if (clean.isEmpty() || clean.size() > MAX_BROKERS) {
            throw invalid("bootstrap_servers: 1 to " + MAX_BROKERS + " brokers");
        }
        options.setBootstrapServers(new ArrayList<>(clean));
        String protocol = StringUtils.defaultIfBlank(options.getSecurityProtocol(), "PLAINTEXT").strip().toUpperCase(Locale.ROOT);
        if (!PROTOCOLS.contains(protocol)) {
            throw invalid("security_protocol: one of " + String.join(", ", PROTOCOLS.stream().sorted().toList()));
        }
        options.setSecurityProtocol(protocol);
        boolean sasl = protocol.startsWith("SASL_");
        String mechanism = StringUtils.trimToNull(options.getSaslMechanism());
        if (sasl) {
            if (mechanism == null || !MECHANISMS.contains(mechanism.toUpperCase(Locale.ROOT))) {
                throw invalid("sasl_mechanism: one of PLAIN, SCRAM-SHA-256, SCRAM-SHA-512 with " + protocol);
            }
            options.setSaslMechanism(mechanism.toUpperCase(Locale.ROOT));
            // Absent: the stream's user ({@code username}) stands in for it when a kafka-mirror is launched.
            if (StringUtils.isNotBlank(options.getSaslUsername())) {
                if (!USER.matcher(options.getSaslUsername().strip()).matches()) {
                    throw invalid("sasl_username: [A-Za-z0-9._@+=-], 256 at most");
                }
                options.setSaslUsername(options.getSaslUsername().strip());
            }
        } else if (mechanism != null || StringUtils.isNotBlank(options.getSaslUsername())) {
            throw invalid("sasl_mechanism, sasl_username: only with SASL_PLAINTEXT or SASL_SSL");
        }
    }

    private static boolean validPort(String digits) {
        int port = Integer.parseInt(digits);
        return port >= 1 && port <= 65535;
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.STREAM_INVALID.wrapAsException(message);
    }
}
