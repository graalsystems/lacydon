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
 * F9.8 (ADR 0053): the run collector ({@code graal.otel.runs.endpoint}) is only reachable if the
 * NetworkPolicy of each run allows it — through an entry of {@code graal.run.network-policy.egress-cidrs}
 * that covers its address AND its port. Without it, the runs' SDKs export into the void, silently.
 * graal-api says so ONCE at startup (WARN), with the entry to add. Nothing is blocked.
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
                .ifPresent(message -> log.warn("Run traces: {}", message));
    }

    /**
     * The problem, if there is one: collector configured, run NetworkPolicy active, and no
     * {@code egress-cidrs} entry that covers one of its addresses on its port. Visible for tests.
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
            return Optional.of("graal.otel.runs.endpoint '" + endpoint + "' is not a URL");
        }
        String host = uri.getHost();
        if (host == null) {
            return Optional.of("graal.otel.runs.endpoint '" + endpoint + "' has no host");
        }
        int port = uri.getPort() > 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        List<InetAddress> addresses = resolver.apply(host);
        if (addresses.isEmpty()) {
            return Optional.of("the run collector host '" + host + "' does not resolve from graal-api: unable to "
                    + "check graal.run.network-policy.egress-cidrs; without a <cidr>:" + port + " entry covering it, "
                    + "the runs' NetworkPolicy blocks the OTLP export");
        }
        for (InetAddress address : addresses) {
            for (RunNetworkPolicies.EgressCidr cidr : cidrs) {
                if (cidr.ports().contains(port) && contains(cidr.cidr(), address)) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of("no entry of graal.run.network-policy.egress-cidrs (GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS) covers "
                + addresses.getFirst().getHostAddress() + ":" + port + " (" + endpoint + ") — the NetworkPolicy of every run "
                + "will block the OTLP export. Add for example '" + addresses.getFirst().getHostAddress()
                + (addresses.getFirst().getAddress().length == 4 ? "/32" : "/128") + ":" + port + "'");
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
