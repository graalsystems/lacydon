package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * F9.8 (ADR 0053) : le collecteur des runs ({@code graal.otel.runs.endpoint}) n'est joignable que si la
 * NetworkPolicy de chaque run l'autorise — par une entrée de {@code graal.run.network-policy.egress-cidrs}
 * qui couvre son adresse ET son port. Sans elle, les SDK des runs exportent dans le vide, en silence.
 * graal-api le dit UNE fois au démarrage (WARN), avec l'entrée à ajouter. Rien n'est bloqué.
 */
@Slf4j
@Component
public class RunTelemetryEgress {

    private final String runsEndpoint;
    private final RunNetworkPolicies policies;

    @Autowired
    public RunTelemetryEgress(@Value("${graal.otel.runs.endpoint:}") String runsEndpoint, RunNetworkPolicies policies) {
        this.runsEndpoint = StringUtils.trimToEmpty(runsEndpoint);
        this.policies = policies;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warnIfUnreachable() {
        problem(this.runsEndpoint, this.policies.isEnabled(), this.policies.egressCidrs(), RunTelemetryEgress::resolve)
                .ifPresent(message -> log.warn("Traces des runs : {}", message));
    }

    /**
     * Le problème, s'il y en a un : collecteur configuré, NetworkPolicy des runs active, et aucune entrée
     * {@code egress-cidrs} qui couvre l'une de ses adresses sur son port. Visible pour les tests.
     */
    static Optional<String> problem(String endpoint, boolean policyEnabled, List<RunNetworkPolicies.EgressCidr> cidrs,
                                    Function<String, List<InetAddress>> resolver) {
        if (StringUtils.isBlank(endpoint) || !policyEnabled) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(endpoint.trim());
        } catch (IllegalArgumentException e) {
            return Optional.of("graal.otel.runs.endpoint « " + endpoint + " » n'est pas une URL");
        }
        String host = uri.getHost();
        if (host == null) {
            return Optional.of("graal.otel.runs.endpoint « " + endpoint + " » n'a pas d'hôte");
        }
        int port = uri.getPort() > 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        List<InetAddress> addresses = resolver.apply(host);
        if (addresses.isEmpty()) {
            return Optional.of("l'hôte du collecteur des runs « " + host + " » ne se résout pas depuis graal-api : impossible de "
                    + "vérifier graal.run.network-policy.egress-cidrs ; sans entrée <cidr>:" + port + " qui le couvre, "
                    + "la NetworkPolicy des runs bloque l'export OTLP");
        }
        for (InetAddress address : addresses) {
            for (RunNetworkPolicies.EgressCidr cidr : cidrs) {
                if (cidr.ports().contains(port) && contains(cidr.cidr(), address)) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of("aucune entrée de graal.run.network-policy.egress-cidrs (GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS) ne couvre "
                + addresses.getFirst().getHostAddress() + ":" + port + " (" + endpoint + ") — la NetworkPolicy de chaque run "
                + "bloquera l'export OTLP. Ajouter par exemple « " + addresses.getFirst().getHostAddress()
                + (addresses.getFirst().getAddress().length == 4 ? "/32" : "/128") + ":" + port + " »");
    }

    static boolean contains(String cidr, InetAddress address) {
        int slash = cidr.indexOf('/');
        try {
            byte[] network = InetAddress.getByName(cidr.substring(0, slash)).getAddress();
            byte[] candidate = address.getAddress();
            if (network.length != candidate.length) {
                return false;
            }
            int bits = Integer.parseInt(cidr.substring(slash + 1));
            int total = network.length * 8;
            if (bits < 0 || bits > total) {
                return false;
            }
            BigInteger mask = bits == 0 ? BigInteger.ZERO
                    : BigInteger.ONE.shiftLeft(total).subtract(BigInteger.ONE).shiftRight(total - bits).shiftLeft(total - bits);
            return new BigInteger(1, network).and(mask).equals(new BigInteger(1, candidate).and(mask));
        } catch (UnknownHostException | RuntimeException e) {
            return false;
        }
    }

    private static List<InetAddress> resolve(String host) {
        try {
            return Arrays.asList(InetAddress.getAllByName(host));
        } catch (UnknownHostException e) {
            return List.of();
        }
    }
}
