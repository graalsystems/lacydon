// SPDX-License-Identifier: Apache-2.0
import { SparklesIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { cn } from '@/lib/utils';

/** Badge violet « Agent » : marque toute ressource ou action issue d'un agent IA (MCP). */
export function AgentBadge({ className, client }: { className?: string; client?: string }) {
  const { t } = useTranslation();
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <span
          className={cn(
            'inline-flex h-5 shrink-0 items-center gap-1 rounded-full bg-agent-subtle px-1.5 text-2xs font-medium text-agent-text',
            className,
          )}
        >
          <SparklesIcon className="size-3" aria-hidden />
          {t('agent.badge')}
        </span>
      </TooltipTrigger>
      <TooltipContent>
        {t('agent.createdBy')}
        {client ? ` · ${t('agent.via', { client })}` : ''}
      </TooltipContent>
    </Tooltip>
  );
}
