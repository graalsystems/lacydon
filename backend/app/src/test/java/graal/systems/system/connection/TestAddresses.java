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
 * Une adresse IPv4 du poste que la politique de destination accepte une fois listée dans
 * {@code graal.connections.allowed-cidrs} : ni boucle locale, ni lien local (refusées quoi qu'il arrive). Pas
 * forcément privée : un poste de CI peut n'avoir qu'une adresse publique ou de documentation (192.0.2.0/24), et
 * {@code docker0} n'est actif que tant qu'un conteneur tourne — un test qui n'acceptait qu'une RFC 1918 se sautait
 * alors en silence.
 */
final class TestAddresses {

    private TestAddresses() {
    }

    /** La première IPv4 joignable d'une interface active, ou {@code null}. */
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
