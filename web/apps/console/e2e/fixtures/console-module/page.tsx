// SPDX-License-Identifier: Apache-2.0
import { PageHeader } from '@/components/patterns';
import { useModuleTranslation } from '@/modules/i18n';
import type { ModulePageProps } from '@/modules/types';

export default function SamplePage({ tenantId, path }: ModulePageProps) {
  const t = useModuleTranslation('sample');
  // `max-w-[437px]` is used nowhere in the console: it proves the module's classes are generated.
  return (
    <div className="max-w-[437px] p-6" data-testid="sample-page">
      <PageHeader
        title={t('page')}
        description={<span data-testid="sample-where">{`${tenantId}:${path}`}</span>}
      />
    </div>
  );
}
