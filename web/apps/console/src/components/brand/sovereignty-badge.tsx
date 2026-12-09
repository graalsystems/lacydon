// SPDX-License-Identifier: Apache-2.0
import { ServerIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { runtimeEnv } from '@/lib/env';
import { cn } from '@/lib/utils';

/**
 * Badge de souveraineté : affiche où tourne l'instance (valeurs de env.js, jamais codées en dur).
 * N'affirme aucune qualification (SecNumCloud, HDS…) : uniquement l'hébergement déclaré par l'opérateur.
 */
export function SovereigntyBadge({
  className,
  infra,
  country,
}: {
  className?: string;
  infra?: string;
  country?: string;
}) {
  const { t } = useTranslation();
  const env = runtimeEnv();
  const label = infra ?? env.hostingLabel;
  if (!label) return null;
  return (
    <span
      className={cn(
        'inline-flex h-6 items-center gap-1.5 rounded-full border border-border bg-surface-1 px-2.5 text-2xs font-medium text-muted-foreground',
        className,
      )}
    >
      <ServerIcon className="size-3 text-primary" aria-hidden />
      {t('login.hostedOn', { infra: label, country: country ?? env.hostingCountry })}
    </span>
  );
}
