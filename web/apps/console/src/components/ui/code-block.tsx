// SPDX-License-Identifier: Apache-2.0
import * as React from 'react';
import { CheckIcon, CopyIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { cn } from '@/lib/utils';
import { Button } from './button';

/**
 * graal (hors CLI shadcn) — bloc de code en lecture : entrée / sortie d'une exécution, JSON,
 * Dockerfile, certificat, commande. En-tête discret (libellé en petites capitales, bouton Copier),
 * corps en Geist Mono sur surface-1, bordure de 1 px, aucune ombre.
 *
 * Les props restantes (dont `data-testid`) vont sur le `<pre>` : un test qui lit le texte du bloc
 * ne lit que le code, jamais le libellé ni le bouton.
 */
function CodeBlock({
  code,
  label,
  copyable = true,
  wrap = false,
  maxHeight,
  className,
  ...props
}: Omit<React.ComponentProps<'pre'>, 'children'> & {
  code: string;
  /** Déjà traduit (« Entrée », « Réponse », « Dockerfile »…). */
  label?: React.ReactNode;
  copyable?: boolean;
  /** Retour à la ligne (certificats, commandes longues) plutôt que défilement horizontal. */
  wrap?: boolean;
  /** Classe de hauteur maximale (`max-h-80`…) ; le bloc défile au-delà. */
  maxHeight?: string;
}) {
  const { t } = useTranslation();
  const [copied, setCopied] = React.useState(false);

  const copy = () =>
    void navigator.clipboard.writeText(code).then(
      () => {
        setCopied(true);
        window.setTimeout(() => setCopied(false), 1500);
      },
      () => toast.error(t('common.copyFailed')),
    );

  const hasHeader = label !== undefined || copyable;

  return (
    <div data-slot="code-block" className="overflow-hidden rounded-lg border bg-surface-1">
      {hasHeader && (
        <div className="flex h-8 items-center justify-between gap-2 border-b bg-surface-2/50 pr-1 pl-3">
          <span className="truncate text-caption text-muted-foreground uppercase">{label}</span>
          {copyable && (
            <Button
              variant="ghost"
              size="icon-xs"
              onClick={copy}
              aria-label={copied ? t('common.copied') : t('common.copy')}
            >
              {copied ? <CheckIcon className="text-success-text" /> : <CopyIcon />}
            </Button>
          )}
        </div>
      )}
      <pre
        data-slot="code-block-content"
        className={cn(
          'overflow-auto p-3 font-mono text-xs leading-5 text-foreground',
          wrap ? 'break-all whitespace-pre-wrap' : 'whitespace-pre',
          maxHeight,
          className,
        )}
        {...props}
      >
        {code}
      </pre>
    </div>
  );
}

export { CodeBlock };
