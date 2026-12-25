package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StandardErrorCodes;
import lombok.extern.slf4j.Slf4j;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The egress of a low-code run to the destinations of ITS secrets (orchestrator decision of
 * 2026-10-02, k3d measurement of the security review): the run's NetworkPolicy only opened DNS, the API,
 * Keycloak and S3 — the declared database was as closed as an arbitrary host, and no SQL connector
 * could reach it.
 *
 * <p>A destination is the {@code lowcode-host} label of a secret that is HANDED OVER (bound to the job's
 * project, to its host, and readable by the job's identity: {@link LowCodeSecrets}); nothing else opens
 * egress, and nothing is opened without a secret handed over. The host is resolved AT LAUNCH: one {@code /32}
 * (or {@code /128}) entry per address, on the destination's port only.</p>
 *
 * <p><strong>Limit, in writing</strong>: if the destination's DNS changes DURING the run, the new
 * address is not opened (the run fails on connection, it never reaches anything else); it will be
 * on the next run. An Azure account ({@code *.blob.core.windows.net}) changes addresses: a long
 * run may lose it.</p>
 *
 * <p>Refused even when bound to a secret: loopback, link-local ({@code 169.254.169.254}, node
 * metadata), null address, multicast.</p>
 */
@Slf4j
final class LowCodeEgress {

    private LowCodeEgress() {
    }

    /** {@code [{cidr, ports}]} for the template; LOWCODE_SECRET error if a destination does not resolve. */
    static List<Map<String, Object>> resolve(Set<String> destinations) {
        return resolve(destinations, message -> StandardErrorCodes.LOWCODE_SECRET.wrapAsException(message), "low-code secret");
    }

    /**
     * The same resolution for another caller (the {@code hive} catalog of a dedicated Trino, ADR 0106, lot H2c): its
     * refusals come out under ITS code, and the log says what the egress is opened for.
     */
    static List<Map<String, Object>> resolve(Set<String> destinations, Function<String, RuntimeException> refusal, String what) {
        List<Map<String, Object>> egress = new ArrayList<>();
        for (String destination : destinations) {
            List<Map<String, Object>> addresses = addresses(destination, refusal, what);
            log.info("Egress ({}) opened to {} ({} address(es))", what, destination, addresses.size());
            egress.addAll(addresses);
        }
        return egress;
    }

    /** One {@code host:port}, without a log line: for the caller that asks again and again. */
    static List<Map<String, Object>> addresses(String destination, Function<String, RuntimeException> refusal, String what) {
        int colon = destination.lastIndexOf(':');
        String host = destination.substring(0, colon);
        int port = Integer.parseInt(destination.substring(colon + 1));
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw refusal.apply("The destination " + destination + " of a " + what + " does not resolve");
        }
        List<Map<String, Object>> egress = new ArrayList<>();
        for (InetAddress address : addresses) {
            if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
                throw refusal.apply("The destination " + destination + " resolves to a refused address");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("cidr", address.getHostAddress() + (address instanceof Inet6Address ? "/128" : "/32"));
            entry.put("ports", List.of(port));
            egress.add(entry);
        }
        return egress;
    }
}
