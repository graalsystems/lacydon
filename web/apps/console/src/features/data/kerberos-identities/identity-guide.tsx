// SPDX-License-Identifier: Apache-2.0
import { BookOpenIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { CodeBlock } from '@/components/ui/code-block';

/**
 * Les commandes du guide d'exploitation `docs/guides/kerberos-keytab-chez-le-client.md` (ADR 0114, lot K3), côté cluster
 * du client : ce n'est pas du texte à traduire, ce sont des commandes. Le Secret est posé par le client, jamais par graal.
 */
const CLUSTER_SECRET_COMMAND =
  'kubectl -n <namespace> create secret generic svc-graal-keytab --from-file=keytab=./svc-graal.keytab';
const DELEGATION_TOKENS_COMMAND = [
  'hdfs fetchdt ./tokens',
  'kubectl -n <namespace> create secret generic svc-graal-tokens --from-file=tokens=./tokens',
].join('\n');

/**
 * L'encart « Côté cluster » de la création d'une identité `cluster-secret` : le résumé du guide (namespace à part,
 * Role sans lecture de Secret, Secret posé par le client, jetons). Replié par défaut ; ouvert, il ne change rien au
 * formulaire.
 */
export function ClusterSecretGuide() {
  const { t } = useTranslation();
  return (
    <details className="group rounded-lg border bg-surface-1 px-3 py-2" data-testid="identity-cluster-guide">
      <summary className="flex cursor-pointer items-center gap-2 text-control font-medium text-foreground">
        <BookOpenIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
        {t('kerberosK2.identities.form.guide.title')}
      </summary>
      <div className="mt-3 space-y-3 text-2xs text-muted-foreground">
        <p>{t('kerberosK2.identities.form.guide.namespace')}</p>
        <p>{t('kerberosK2.identities.form.guide.role')}</p>
        <p>{t('kerberosK2.identities.form.guide.secret')}</p>
        <CodeBlock
          code={CLUSTER_SECRET_COMMAND}
          label={t('kerberosK2.identities.form.guide.commandSecret')}
          wrap
          className="text-2xs"
        />
        <p>{t('kerberosK2.identities.form.guide.tokens')}</p>
        <CodeBlock
          code={DELEGATION_TOKENS_COMMAND}
          label={t('kerberosK2.identities.form.guide.commandTokens')}
          wrap
          className="text-2xs"
        />
      </div>
    </details>
  );
}
