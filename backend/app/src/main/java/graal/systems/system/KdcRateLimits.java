package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.net.InetAddresses;
import org.apache.commons.lang3.StringUtils;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The rates of the managed KDC's routes for users (lot KG2c, ADR 0114): fixed windows of one minute, in memory, PER
 * REPLICA (as {@code PublicPostRateLimit}, audit R3.6: N replicas give N times the budget; the limit bounds a cost, it is
 * not an access control).
 *
 * <ul>
 *   <li>{@code me/*} (client-config, certificate): {@code me} per (tenant, {@code sub}) — an authenticated human;</li>
 *   <li>the anonymous KKDCP relay: {@code proxyPerClient} per client address ({@code X-Real-IP}, never
 *       {@code X-Forwarded-For[0]}, rule 10; an IPv6 by its /56 — a subscriber holds at least that much; without it a
 *       single « unidentified » bucket); then {@code proxyPerUser} per KNOWN {@code proxyId} of a user (revue de DK1,
 *       2026-12-06 : one {@code proxyId} per user) and {@code proxyPerKdc} per KDC (all its users together), and
 *       {@code proxyPerFormerKdcKey} per KDC for its FORMER {@code proxyId} (second review of DK1, 2026-12-07: a budget
 *       of its own, outside {@code proxyPerKdc} — a few addresses that send TGS-REQ by that key no longer exhaust the
 *       budget of the KDC's users), and {@code proxyGlobal} for
 *       the UNKNOWN or malformed ones of the replica (revue KG2c n° 2 : a sweep of random ids never eats the budget of
 *       the tenants that use their KDC). 128 random bits are not guessed: the different thresholds tell nothing a 200 does
 *       not tell already.</li>
 * </ul>
 */
public final class KdcRateLimits {

    public static final String UNIDENTIFIED = "unidentified";
    private static final String GLOBAL = "*";

    private final int me;
    private final int proxyPerClient;
    private final int proxyPerUser;
    private final int proxyPerKdc;
    private final int proxyGlobal;
    private final int proxyPerFormerKdcKey;
    private final Cache<String, AtomicInteger> meCounters = window(100_000);
    private final Cache<String, AtomicInteger> clientCounters = window(100_000);
    private final Cache<String, AtomicInteger> kdcCounters = window(100_000);
    private final Cache<String, AtomicInteger> userCounters = window(100_000);
    private final Cache<String, AtomicInteger> formerKdcKeyCounters = window(100_000);
    /** Apart: the eviction by size of the others must never reset it. */
    private final Cache<String, AtomicInteger> globalCounter = window(1);

    /**
     * {@code proxyPerUser} = {@code proxyPerFormerKdcKey} = {@code proxyPerKdc} (the tests of KG2c, where the key of the KDC
     * was the only one).
     */
    public KdcRateLimits(int me, int proxyPerClient, int proxyPerKdc, int proxyGlobal) {
        this(me, proxyPerClient, proxyPerKdc, proxyPerKdc, proxyGlobal, proxyPerKdc);
    }

    /** {@code proxyPerFormerKdcKey} = {@value #DEFAULT_PER_FORMER_KDC_KEY} (the tests of the first review of DK1). */
    public KdcRateLimits(int me, int proxyPerClient, int proxyPerUser, int proxyPerKdc, int proxyGlobal) {
        this(me, proxyPerClient, proxyPerUser, proxyPerKdc, proxyGlobal, DEFAULT_PER_FORMER_KDC_KEY);
    }

    /** The default of {@code graal.kerberos.rate.proxy-per-former-kdc-key-per-minute}. */
    public static final int DEFAULT_PER_FORMER_KDC_KEY = 60;

    public KdcRateLimits(int me, int proxyPerClient, int proxyPerUser, int proxyPerKdc, int proxyGlobal, int proxyPerFormerKdcKey) {
        this.proxyPerFormerKdcKey = positive(proxyPerFormerKdcKey, "proxy per former KDC key");
        this.me = positive(me, "me");
        this.proxyPerClient = positive(proxyPerClient, "proxy per client");
        this.proxyPerUser = positive(proxyPerUser, "proxy per user");
        this.proxyPerKdc = positive(proxyPerKdc, "proxy per KDC");
        this.proxyGlobal = positive(proxyGlobal, "proxy global");
    }

    /** The defaults of {@code application.yml}. */
    public static KdcRateLimits defaults() {
        return new KdcRateLimits(30, 60, 60, 600, 3000, DEFAULT_PER_FORMER_KDC_KEY);
    }

    private static int positive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException("KDC rate limit " + name + " must be positive, not " + value);
        }
        return value;
    }

    private static Cache<String, AtomicInteger> window(long size) {
        return CacheBuilder.newBuilder().expireAfterWrite(1, TimeUnit.MINUTES).maximumSize(size).build();
    }

    private static int increment(Cache<String, AtomicInteger> cache, String key) {
        try {
            return cache.get(key, AtomicInteger::new).incrementAndGet();
        } catch (ExecutionException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** One call of a {@code me/*} route by this user; false: 429. */
    public boolean admitMe(String tenantId, String subject) {
        return increment(this.meCounters, tenantId + "|" + subject) <= this.me;
    }

    /** One request of the relay from this client address; false: 429. */
    public boolean admitClient(String clientKey) {
        return increment(this.clientCounters, clientKey) <= this.proxyPerClient;
    }

    /** One request for a KNOWN KDC by the {@code proxyId} of one of its users (by the KDC id: all of them together); false: 429. */
    public boolean admitKdc(String kdcId) {
        return increment(this.kdcCounters, kdcId) <= this.proxyPerKdc;
    }

    /**
     * One request by the FORMER {@code proxyId} of a KDC (TGS-REQ only, until its deadline), by the KDC id, in a budget of
     * its own: never counted in {@link #admitKdc}; false: 429.
     */
    public boolean admitFormerKdcKey(String kdcId) {
        return increment(this.formerKdcKeyCounters, kdcId) <= this.proxyPerFormerKdcKey;
    }

    /** One request for the KNOWN {@code proxyId} of a user; false: 429. */
    public boolean admitUser(String proxyId) {
        return increment(this.userCounters, proxyId) <= this.proxyPerUser;
    }

    /** One request for an unknown or malformed {@code proxyId}; false: 429. */
    public boolean admitUnknown() {
        return increment(this.globalCounter, GLOBAL) <= this.proxyGlobal;
    }

    /** The bucket of a client from {@code X-Real-IP} (the edge overwrites it with the real address). */
    public static String clientKey(String realIp) {
        String value = StringUtils.trimToNull(realIp);
        if (value == null) {
            return UNIDENTIFIED;
        }
        String literal = value.startsWith("[") && value.endsWith("]") ? value.substring(1, value.length() - 1) : value;
        if (!InetAddresses.isInetAddress(literal)) {
            return UNIDENTIFIED;
        }
        InetAddress parsed = InetAddresses.forString(literal);
        if (parsed instanceof Inet4Address) {
            return parsed.getHostAddress();
        }
        byte[] prefix = Arrays.copyOf(parsed.getAddress(), 16);
        Arrays.fill(prefix, 7, 16, (byte) 0);
        try {
            return InetAddress.getByAddress(prefix).getHostAddress() + "/56";
        } catch (UnknownHostException e) {
            return UNIDENTIFIED;
        }
    }
}
