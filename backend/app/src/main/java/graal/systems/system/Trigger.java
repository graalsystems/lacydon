// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;
import java.util.List;

/**
 * Un déclencheur sur événement (2026-10-10, registre F3.11, ADR 0046) : il lance un run de sa CIBLE
 * (un job ou un workflow de son projet) quand un événement arrive.
 *
 * <ul>
 *   <li>{@value #RUN_COMPLETED} : la fin d'un run d'une SOURCE ({@code sourceKind} job ou workflow,
 *   {@code sourceId}), dans l'un des {@code statuses} (défaut : {@code complete}) ;</li>
 *   <li>{@value #OBJECT_CREATED} : l'arrivée d'un objet sous {@code prefix} dans un bucket du locataire
 *   ({@code sourceKind} = bucket, {@code sourceId}) — capteur interrogé par la réplique leader ; les
 *   objets présents à la création du déclencheur ne lancent rien ;</li>
 *   <li>{@value #WEBHOOK} : un appel {@code POST /triggers/{id}/hooks} signé HMAC-SHA256 par le secret
 *   du déclencheur, rendu UNE fois à la création (ou à la rotation), scellé en base.</li>
 * </ul>
 * Un événement ne lance qu'un run (mémoire {@code s_system.run_trigger_event}) ; le run reçoit
 * {@code GRAAL_TRIGGER} et {@code GRAAL_TRIGGER_EVENT}.
 */
@Data
public class Trigger {

    public static final String RUN_COMPLETED = "run_completed";
    public static final String OBJECT_CREATED = "object_created";
    public static final String WEBHOOK = "webhook";
    public static final List<String> TYPES = List.of(RUN_COMPLETED, OBJECT_CREATED, WEBHOOK);
    public static final String BUCKET = "bucket";

    private String id;
    private String projectId;
    private String name;
    private String description;
    private Boolean enabled = Boolean.TRUE;
    private String type;
    /** {@code job} ou {@code workflow}. */
    private String targetKind;
    private String targetId;
    private String infrastructureId;
    private String deviceId;
    /** {@code job}, {@code workflow} (run_completed) ou {@code bucket} (object_created). */
    private String sourceKind;
    private String sourceId;
    private List<String> statuses;
    private String prefix;
    /** Le secret EN CLAIR d'un webhook : seulement dans la réponse de création et de rotation. */
    private String secret;
    /** L'URL PUBLIQUE du webhook ({@code graal.system.triggers.public-url} + chemin), rendue, jamais écrite. */
    private String hookUrl;
    private boolean baselined;
    private String owner;
    private Instant created;
    private Instant updated;
    private Instant lastFiredAt;
}
