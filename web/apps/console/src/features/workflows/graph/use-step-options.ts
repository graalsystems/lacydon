// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { infrastructuresQuery, jobsQuery, workflowsQuery } from '@/api/queries';
import type { FieldOption } from '@/components/patterns';
import { everyDeviceQuery } from '@/features/admin/devices/device-api';
import { everyEndpointQuery } from '@/features/admin/endpoints/endpoint-api';
import { gatewayModelsQuery, type GatewayModel } from '@/features/ai/llm/llm-api';
import { ragIndexesQuery } from '@/features/ai/rag/rag-api';
import { bucketsQuery } from '@/features/data/buckets/bucket-api';
import { connectionsQuery } from '@/features/data/connections/connection-api';
import type { OptionSource } from './step-types';

type Named = { id?: string; name?: string };
const toOptions = (items: readonly Named[] | undefined): FieldOption[] | undefined =>
  items
    ?.filter((item): item is Named & { id: string } => Boolean(item.id))
    .map((item) => ({ value: item.id, label: item.name ? `${item.name} · ${item.id}` : item.id }));

/** The gateway models, chat ones first, each with its capability in the label. */
export function gatewayModelOptions(models: readonly GatewayModel[] | undefined): FieldOption[] | undefined {
  if (!models) return undefined;
  const rank = (model: GatewayModel) => (model.capability === 'embedding' ? 1 : 0);
  return models
    .filter((model): model is GatewayModel & { id: string } => Boolean(model.id))
    .toSorted((a, b) => rank(a) - rank(b) || a.id.localeCompare(b.id))
    .map((model) => ({
      value: model.id,
      label: model.capability ? `${model.id} · ${model.capability}` : model.id,
    }));
}

/**
 * The project lists a step field can offer. A list is requested only if the selected step
 * needs it (`needed`): opening the editor does not fire eight requests. A list that failed
 * (501 included) or is still loading returns `undefined`: the field becomes a text field again.
 */
export function useStepOptions(
  tenantId: string,
  projectId: string,
  needed: ReadonlySet<OptionSource>,
  currentWorkflowId: string | undefined,
): Partial<Record<OptionSource, FieldOption[]>> {
  const on = (source: OptionSource) => needed.has(source);
  const jobs = useQuery({ ...jobsQuery(tenantId, projectId), enabled: on('jobs') });
  const workflows = useQuery({ ...workflowsQuery(tenantId, projectId, 0, 100), enabled: on('workflows') });
  const connections = useQuery({ ...connectionsQuery(tenantId, projectId), enabled: on('httpConnections') });
  const endpoints = useQuery({ ...everyEndpointQuery(tenantId, projectId), enabled: on('endpoints') });
  const ragIndexes = useQuery({ ...ragIndexesQuery(tenantId, projectId), enabled: on('ragIndexes') });
  const buckets = useQuery({ ...bucketsQuery(tenantId), enabled: on('buckets') });
  const infrastructures = useQuery({ ...infrastructuresQuery(tenantId), enabled: on('infrastructures') });
  const devices = useQuery({ ...everyDeviceQuery(tenantId), enabled: on('devices') });
  const llmModels = useQuery({ ...gatewayModelsQuery(tenantId), enabled: on('llmModels') });
  return {
    jobs: toOptions(jobs.data?.items),
    // A workflow does not launch itself (the server also refuses any indirect cycle).
    workflows: toOptions(workflows.data?.items.filter((workflow) => workflow.id !== currentWorkflowId)),
    httpConnections: toOptions(connections.data?.filter((connection) => connection.type === 'http')),
    endpoints: toOptions(endpoints.data?.items),
    ragIndexes: toOptions(ragIndexes.data),
    buckets: toOptions(buckets.data),
    infrastructures: toOptions(infrastructures.data),
    devices: toOptions(devices.data?.items),
    llmModels: gatewayModelOptions(llmModels.data),
  };
}
