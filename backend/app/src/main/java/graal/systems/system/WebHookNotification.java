package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.util.Map;

/**
 * A webhook alert. Since 2026-10-19 (workstream P2 "product alerts"):
 * <ul>
 *   <li>{@code id} is set by the SERVER on the first write of the notification; it designates the
 *   signing secret and the deliveries in the history;</li>
 *   <li>{@code secret} (HMAC-SHA256 of {@code X-Graal-Signature}) is returned only ONCE, in the
 *   response of the write that created it; it is sealed by the tenant's vault
 *   ({@code s_system.notification_secret}) and is never written into the job JSON;</li>
 *   <li>{@code includeLogTail}: the end of the run log goes into the failure alert (false by default:
 *   a log can contain data).</li>
 * </ul>
 */
@Data
public class WebHookNotification implements Notification {
    private String id;
    private String url;
    private String method;
    /** Often a token of the recipient: never in a log (toString). */
    @lombok.ToString.Exclude
    private Map<String, String> headers;
    /** Returned only once; never persisted in clear text, never in a log. */
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private String secret;
    private Boolean includeLogTail;
}
