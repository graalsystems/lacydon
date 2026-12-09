// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { PageHeader } from '@/components/patterns';
import { CodeAssistantPanel } from './code-assistant-panel';

/** Projet → « Assistant de code » : la page outil, pour du code qui ne vit pas encore dans un job. */
export function CodeAssistantPage({ projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  return (
    <div className="mx-auto max-w-4xl space-y-6 px-6 py-5" data-testid="code-assistant-page">
      <PageHeader title={t('ai.assist.code.title')} description={t('ai.assist.code.subtitle')} />
      <CodeAssistantPanel projectId={projectId} />
    </div>
  );
}
