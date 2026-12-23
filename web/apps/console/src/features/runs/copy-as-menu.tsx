// SPDX-License-Identifier: Apache-2.0
import { ChevronDownIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { runtimeEnv } from '@/lib/env';
import { absoluteApiBase, curlSnippet, mcpSnippet } from './copy-as';

/**
 * "Copy as…" menu: curl and MCP tool call, built from the runtime configuration
 * (`apiUrl`), the tenant of the URL and the job/run pair. No more CLI entry: the `graal`
 * command does not exist (perimeter-v1 §8). Details and evidence: `copy-as.ts`.
 */
export function CopyAsMenu({ tenantId, jobId, runId }: { tenantId: string; jobId: string; runId: string }) {
  const { t } = useTranslation();
  const origin = typeof window === 'undefined' ? 'http://localhost' : window.location.origin;
  const apiBase = absoluteApiBase(runtimeEnv().apiUrl, origin);

  const copy = (format: string, value: string) => {
    void navigator.clipboard?.writeText(value);
    toast.success(t('run.copiedAs', { format }));
  };

  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button variant="outline" size="sm" data-testid="run-copy-as">
          {t('run.copyAs')}
          <ChevronDownIcon className="size-3.5 text-muted-foreground" />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-56">
        <DropdownMenuItem
          onSelect={() => copy(t('run.copyAsCurl'), curlSnippet({ apiBase, tenantId, jobId, runId }))}
        >
          {t('run.copyAsCurl')}
        </DropdownMenuItem>
        <DropdownMenuItem onSelect={() => copy(t('run.copyAsMcp'), mcpSnippet({ jobId, runId }))}>
          {t('run.copyAsMcp')}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
