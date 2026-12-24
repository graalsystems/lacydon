// SPDX-License-Identifier: Apache-2.0
import { BookOpenIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { CodeBlock } from '@/components/ui/code-block';

/**
 * The commands of the operations guide `docs/guides/kerberos-keytab-on-premises.md` (ADR 0114, lot K3), on the
 * customer's cluster side: this is not text to translate, they are commands. The Secret is set by the customer,
 * never by graal.
 */
const CLUSTER_SECRET_COMMAND =
  'kubectl -n <namespace> create secret generic svc-graal-keytab --from-file=keytab=./svc-graal.keytab';
const DELEGATION_TOKENS_COMMAND = [
  'hdfs fetchdt ./tokens',
  'kubectl -n <namespace> create secret generic svc-graal-tokens --from-file=tokens=./tokens',
].join('\n');

/**
 * The "On the cluster side" box of the creation of a `cluster-secret` identity: the summary of the guide
 * (separate namespace, Role without Secret read, Secret set by the customer, tokens). Collapsed by default;
 * open, it changes nothing in the form.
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
