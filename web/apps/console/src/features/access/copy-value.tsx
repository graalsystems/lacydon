// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, CopyIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';

/**
 * Une valeur non secrète à recopier ailleurs (identifiant client, URI de redirection) : texte à
 * chasse fixe et bouton « Copier ». Un secret ne passe JAMAIS par ici : il vit dans `SecretReveal`,
 * le temps d'un seul affichage.
 */
export function CopyValue({ value, label, testId }: { value: string; label: string; testId?: string }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      toast.success(t('access.common.copied'));
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      toast.error(t('access.common.copyFailed'));
    }
  };
  return (
    <span className="inline-flex min-w-0 items-center gap-1.5" {...(testId ? { 'data-testid': testId } : {})}>
      <span className="min-w-0 font-mono text-xs break-all text-foreground">{value}</span>
      <Button
        type="button"
        variant="ghost"
        size="icon-xs"
        onClick={() => void copy()}
        aria-label={t('access.common.copyLabel', { what: label })}
      >
        {copied ? <CheckIcon className="text-success" /> : <CopyIcon />}
      </Button>
    </span>
  );
}
