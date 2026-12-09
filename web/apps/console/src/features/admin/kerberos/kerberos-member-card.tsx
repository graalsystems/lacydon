// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { DownloadIcon, TicketIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { saveBlob } from '@/lib/download';
import { kerberosClientConfigQuery, PKINIT_ANCHORS_MARKER, type KerberosClientConfig } from './kerberos-api';
import { caFileName, cliCommands, isKerberosRefusal, krb5FileName } from './kerberos-model';

function Fact({ label, children, testId }: { label: string; children: ReactNode; testId: string }) {
  return (
    <div className="min-w-0 space-y-1" data-testid={testId}>
      <dt className="text-caption text-muted-foreground uppercase">{label}</dt>
      <dd className="text-body break-all text-foreground">{children}</dd>
    </div>
  );
}

/**
 * La carte « Kerberos » du membre (ADR 0114, KG2e) — onglet `?tab=kerberos` du profil (`/$tenant/me`). Ce qu'un poste
 * doit savoir pour obtenir un ticket du KDC géré PAR SON SSO : realm, principal attendu, adresse du KDC, autorité
 * PKINIT (`ca_pem`, téléchargeable) et `krb5.conf` rendu par graal, lus de `GET /kerberos/kdc/me/client-config`
 * (LECTURE seule : le principal n'est créé qu'au premier `graal kinit`), puis les commandes de la CLI pour CE locataire.
 *
 * Le jeton de la console vaut sur cette route (un humain du realm du locataire) ; un administrateur de la plateforme
 * reçoit 403. La console ne demande JAMAIS de certificat : la clé privée naît et reste sur le poste (`graal kinit`).
 */
export function KerberosMemberCard({ tenantId }: { tenantId: string }) {
  const config = useQuery(kerberosClientConfigQuery(tenantId));

  if (config.isPending) return <ResourceState kind="loading" rows={3} />;
  if (config.error) return <CardProblem error={config.error} />;
  return <ClientConfig tenantId={tenantId} config={config.data} />;
}

/** Les refus attendus (pas de KDC, SSO fermé, nom inutilisable, non humain, fonction coupée) : un état, pas une panne. */
function CardProblem({ error }: { error: unknown }) {
  const { t } = useTranslation();
  const refusal = isKerberosRefusal(error);
  if (refusal)
    return (
      <ResourceState
        kind={refusal === 'unavailable' ? 'unavailable' : 'empty'}
        title={t(`kerberos.card.states.${refusal}.title`)}
        description={t(`kerberos.card.states.${refusal}.description`)}
      />
    );
  return <ResourceState kind={classifyError(error)} detail={errorDetail(error)} error={error} />;
}

function ClientConfig({ tenantId, config }: { tenantId: string; config: KerberosClientConfig }) {
  const { t } = useTranslation();
  const realm = config.realm;
  const commands = cliCommands(window.location.origin, tenantId);
  const download = (text: string, name: string) =>
    saveBlob(new Blob([text], { type: 'text/plain;charset=utf-8' }), name);

  return (
    <div className="space-y-5" data-testid="kerberos-card">
      <section className="space-y-4 rounded-xl border bg-surface-1 p-4">
        <h2 className="flex items-center gap-2 text-caption text-muted-foreground uppercase">
          <TicketIcon className="size-3.5" aria-hidden />
          {t('kerberos.card.title')}
        </h2>
        <dl className="grid grid-cols-1 gap-4 md:grid-cols-3">
          <Fact label={t('kerberos.card.realm')} testId="kerberos-card-realm">
            <span className="font-mono">{realm}</span>
          </Fact>
          <Fact label={t('kerberos.card.principal')} testId="kerberos-card-principal">
            <span className="font-mono">{config.principal}</span>
          </Fact>
          <Fact label={t('kerberos.card.kdc')} testId="kerberos-card-kdc">
            <span className="font-mono text-table">{config.proxy_url ?? config.kdc}</span>
          </Fact>
        </dl>
        <p className="text-2xs text-muted-foreground" data-testid="kerberos-card-reach">
          {config.proxy_url ? t('kerberos.card.reachProxy') : t('kerberos.card.reachCluster')}
        </p>
        <p className="text-2xs text-muted-foreground">{t('kerberos.card.principalHelp')}</p>
      </section>

      <section className="space-y-2" data-testid="kerberos-card-commands">
        <h3 className="text-caption text-muted-foreground uppercase">{t('kerberos.card.commandsTitle')}</h3>
        <p className="text-2xs text-muted-foreground">{t('kerberos.card.commandsHelp')}</p>
        <CodeBlock
          code={commands}
          label={t('kerberos.card.commandsLabel')}
          wrap
          data-testid="kerberos-card-cli"
        />
      </section>

      {config.ca_pem && (
        <section className="space-y-2" data-testid="kerberos-card-ca">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-caption text-muted-foreground uppercase">{t('kerberos.card.caTitle')}</h3>
            <Button
              variant="outline"
              size="sm"
              onClick={() => download(config.ca_pem ?? '', caFileName(realm))}
              data-testid="kerberos-card-ca-download"
            >
              <DownloadIcon aria-hidden />
              {t('kerberos.card.download', { file: caFileName(realm) })}
            </Button>
          </div>
          <p className="text-2xs text-muted-foreground">{t('kerberos.card.caHelp')}</p>
        </section>
      )}

      {config.krb5_conf && (
        <section className="space-y-2" data-testid="kerberos-card-krb5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-caption text-muted-foreground uppercase">{t('kerberos.card.krb5Title')}</h3>
            <Button
              variant="outline"
              size="sm"
              onClick={() => download(config.krb5_conf ?? '', krb5FileName(realm))}
              data-testid="kerberos-card-krb5-download"
            >
              <DownloadIcon aria-hidden />
              {t('kerberos.card.download', { file: krb5FileName(realm) })}
            </Button>
          </div>
          <p className="text-2xs text-muted-foreground">
            {t('kerberos.card.krb5Help', { marker: PKINIT_ANCHORS_MARKER })}
          </p>
          <CodeBlock
            code={config.krb5_conf}
            label="krb5.conf"
            maxHeight="max-h-80"
            data-testid="kerberos-card-krb5-text"
          />
        </section>
      )}
    </div>
  );
}
