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
 * La page « Abonnement » d'une installation {@code self-hosted} (ADR 0089, décision 4 et chantier 5) : les vCPU
 * souscrits auprès de l'éditeur, le quota CPU du namespace des runs, et le pic réellement alloué sur la période. Un champ
 * inconnu est rendu {@code null}, jamais 0 : la console dit pourquoi ({@code vcpu_quota_status}, réglage absent).
 *
 * @param mode                 le modèle de facturation ({@code self-hosted} ; en {@code saas}, l'opération répond 501)
 * @param period               la fenêtre du pic
 * @param vcpuSubscribed       {@code graal.billing.subscription.vcpu} ; {@code null} = non renseigné
 * @param vcpuQuota            le plafond CPU du ResourceQuota du namespace des runs ; {@code null} = voir le statut
 * @param vcpuQuotaStatus      {@code ok}, {@code forbidden}, {@code absent}, {@code no_infrastructure}, {@code error},
 *                             {@code unavailable}
 * @param vcpuQuotaKey         la clé du quota qui borne ({@code limits.cpu}, {@code requests.cpu}, {@code cpu})
 * @param runNamespace         le namespace lu
 * @param vcpuInUse            ce que le quota compte comme alloué maintenant ({@code status.used})
 * @param vcpuPeakAllocated    le pic des vCPU alloués sur la période (0 = rien d'alloué ; {@code null} = des usages
 *                             sans taille connue seulement)
 * @param vcpuPeakAt           l'instant du pic
 * @param unsizedInstanceTypes les types d'instance d'usages de la période absents du catalogue (non comptés)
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
        @JsonProperty("unsized_instance_types") List<String> unsizedInstanceTypes) {

    /** La fenêtre {@code [from, to]}. */
    public record Period(Instant from, Instant to) {
    }
}
