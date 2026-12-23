package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The {@code Idempotency-Key} header of creations ({@code POST /jobs/{jobId}/runs}, {@code POST
 * /projects/{projectId}/jobs}): its bounds, its retention period, the fingerprint of what it designates.
 *
 * <p>Contract: the key is chosen by the caller (a UUID, or an identifier of their request); it is
 * <strong>reserved</strong> for (tenant, caller, operation). A replay with the same key and the same target
 * returns
 * the already created resource ({@code 200}, {@value #REPLAYED_HEADER} header) instead of creating a second
 * one; the
 * same key for ANOTHER target is refused (409 {@code IDEMPOTENCY_KEY_REUSED}); a replay while the first
 * request is still running answers 409 {@code IDEMPOTENCY_KEY_IN_PROGRESS} with {@code Retry-After}. Kept for
 * {@link #RETENTION}; beyond that, the key no longer exists and designates a new creation.</p>
 */
public final class IdempotencyKeys {

    public static final String HEADER = "Idempotency-Key";
    /** Set to {@code true} on the response of a replay: the returned resource was not created by THIS request. */
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";
    /** How long a key stays reserved. Documented in the contract ({@code Idempotency-Key}). */
    public static final Duration RETENTION = Duration.ofHours(24);
    public static final int MAX_LENGTH = 255;

    /** Printable ASCII without spaces: a key gets copied into a log, a URL, a spreadsheet. */
    private static final Pattern VALID = Pattern.compile("^[\\x21-\\x7E]{1," + MAX_LENGTH + "}$");

    private IdempotencyKeys() {
    }

    /**
     * The request's key: empty if the header is absent; 400 {@code INVALID_IDEMPOTENCY_KEY} if it is repeated,
     * empty,
     * too long or outside printable ASCII.
     */
    public static Optional<String> parse(List<String> headerValues) {
        if (headerValues == null || headerValues.isEmpty()) {
            return Optional.empty();
        }
        if (headerValues.size() > 1) {
            throw StandardErrorCodes.INVALID_IDEMPOTENCY_KEY.wrapAsException("the header must appear once");
        }
        String value = headerValues.getFirst() == null ? "" : headerValues.getFirst().trim();
        if (!VALID.matcher(value).matches()) {
            throw StandardErrorCodes.INVALID_IDEMPOTENCY_KEY.wrapAsException(
                    "1 to " + MAX_LENGTH + " printable ASCII characters, without space");
        }
        return Optional.of(value);
    }

    /** SHA-256 fingerprint (hex) of the parts, unambiguously separated: what the key designates. */
    public static String fingerprint(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                byte[] bytes = (part == null ? "" : part).getBytes(StandardCharsets.UTF_8);
                digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) ':');
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
