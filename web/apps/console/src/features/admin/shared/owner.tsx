// SPDX-License-Identifier: Apache-2.0
import { EntityRef } from '@/features/references/entity-ref';

/**
 * `owner` of a resource: the ID of the user who created it (`WorkspaceManager`,
 * `EndpointManager`, `BridgeManager`). Resolved to a name and a link by `GET /users`, then
 * `GET /identities` (an agent token); otherwise the short id — never invented.
 */
export function OwnerName({ tenantId, owner }: { tenantId: string; owner: string | undefined }) {
  return <EntityRef tenantId={tenantId} kind="principal" id={owner} />;
}
