package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

/**
 * An IPv4 address of the workstation that the destination policy accepts once listed in
 * {@code graal.connections.allowed-cidrs}: neither loopback nor link-local (refused whatever happens). Not
 * necessarily private: a CI machine may only have a public or documentation address (192.0.2.0/24), and
 * {@code docker0} is only active while a container is running — a test that only accepted RFC 1918 was then
 * silently skipped.
 */
final class TestAddresses {

    private TestAddresses() {
    }

    /** The first reachable IPv4 of an active interface, or {@code null}. */
    static String reachableIpv4() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()
                            && !address.isAnyLocalAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
            return null;
        } catch (SocketException e) {
            throw new IllegalStateException(e);
        }
    }
}
