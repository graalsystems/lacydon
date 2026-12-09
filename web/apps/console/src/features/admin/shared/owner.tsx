// SPDX-License-Identifier: Apache-2.0
import { EntityRef } from '@/features/references/entity-ref';

/**
 * `owner` d'une ressource : l'IDENTIFIANT de l'utilisateur qui l'a créée (`WorkspaceManager`,
 * `EndpointManager`, `BridgeManager`). Résolu en nom et en lien par `GET /users`, puis
 * `GET /identities` (un jeton d'agent) ; sinon l'identifiant court — jamais inventé.
 */
export function OwnerName({ tenantId, owner }: { tenantId: string; owner: string | undefined }) {
  return <EntityRef tenantId={tenantId} kind="principal" id={owner} />;
}
