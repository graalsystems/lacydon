package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * The "Subscription" page of a {@code self-hosted} installation (ADR 0089, decision 4 and workstream 5): the
 * vCPUs
 * subscribed with the vendor, the CPU quota of the runs namespace, and the peak actually allocated over the
 * period. An
 * unknown field is returned as {@code null}, never 0: the console says why ({@code vcpu_quota_status}, missing
 * setting).
 *
 * @param mode                 the billing model ({@code self-hosted}; in {@code saas}, the operation answers
 * 501)
 * @param period               the window of the peak
 * @param vcpuSubscribed       {@code graal.billing.subscription.vcpu}; {@code null} = not filled in
 * @param vcpuQuota            the CPU ceiling of the runs namespace ResourceQuota; {@code null} = see the status
 * @param vcpuQuotaStatus      {@code ok}, {@code forbidden}, {@code absent}, {@code no_infrastructure}, {@code
 * error},
 *                             {@code unavailable}
 * @param vcpuQuotaKey         the quota key that bounds ({@code limits.cpu}, {@code requests.cpu}, {@code cpu})
 * @param runNamespace         the namespace read
 * @param vcpuInUse            what the quota counts as allocated now ({@code status.used})
 * @param vcpuPeakAllocated    the peak of allocated vCPUs over the period (0 = nothing allocated; {@code null} =
 * only
 *                             usage of unknown size)
 * @param vcpuPeakAt           the instant of the peak
 * @param unsizedInstanceTypes the instance types of the period's usage missing from the catalog (not counted)
 * @param months               the peak of each UTC calendar month of the period, the oldest first
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record SubscriptionUsage(
        String mode,
        Period period,
        @JsonProperty("vcpu_subscribed") BigDecimal vcpuSubscribed,
        @JsonProperty("vcpu_quota") BigDecimal vcpuQuota,
        @JsonProperty("vcpu_quota_status") String vcpuQuotaStatus,
        @JsonProperty("vcpu_quota_key") String vcpuQuotaKey,
        @JsonProperty("run_namespace") String runNamespace,
        @JsonProperty("vcpu_in_use") BigDecimal vcpuInUse,
        @JsonProperty("vcpu_peak_allocated") BigDecimal vcpuPeakAllocated,
        @JsonProperty("vcpu_peak_at") Instant vcpuPeakAt,
        @JsonProperty("unsized_instance_types") List<String> unsizedInstanceTypes,
        List<Month> months) {

    /** The window {@code [from, to]}. */
    public record Period(Instant from, Instant to) {
    }

    /**
     * One UTC calendar month of the period, for the monthly statement.
     *
     * @param month                {@code yyyy-MM}
     * @param complete             the month is over and entirely in the period; otherwise the figures only cover a
     *                             part of it
     * @param vcpuPeakAllocated    as in the period: 0 = nothing allocated, {@code null} = only usage of unknown size
     * @param vcpuPeakAt           the instant of the peak
     * @param unsizedInstanceTypes the instance types of the month's usage missing from the catalog (not counted)
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Month(
            String month,
            boolean complete,
            @JsonProperty("vcpu_peak_allocated") BigDecimal vcpuPeakAllocated,
            @JsonProperty("vcpu_peak_at") Instant vcpuPeakAt,
            @JsonProperty("unsized_instance_types") List<String> unsizedInstanceTypes) {
    }
}
