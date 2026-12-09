// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { TriangleAlertIcon } from 'lucide-react';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  classifyError,
  PageHeader,
  ResourceForm,
  ResourceState,
  errorDetail,
  useCan,
} from '@/components/patterns';
import { Sigle } from '@/components/brand/logo';
import { Button } from '@/components/ui/button';
import {
  brandingOf,
  contrastWithWhite,
  deleteLogo,
  isUploadedLogoPath,
  LOGO_MAX_BYTES,
  LOGO_TYPES,
  MIN_CONTRAST,
  patchStyle,
  putLogo,
  styleKeys,
  styleQuery,
  type Branding,
  type ContractStyle,
} from './style-api';
import {
  toWhiteLabelPayload,
  whiteLabelFieldOf,
  whiteLabelFields,
  whiteLabelSchema,
  whiteLabelValues,
} from './white-label-forms';

/** `400 STYLE_INVALID` : le message du backend nomme le champ — il va sur ce champ. */
function styleServerErrors(error: ApiError): { fields?: Record<string, string> } {
  if (error.code !== 'STYLE_INVALID') return {};
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    message?: unknown;
    reason?: unknown;
  };
  const message = [body.reason, body.message].find((value): value is string => typeof value === 'string');
  const field = message ? whiteLabelFieldOf(message) : undefined;
  return field && message ? { fields: { [field]: message } } : {};
}

/** Aperçu de la marque telle que la barre latérale la montrera, et le contraste du bouton principal. */
function Preview({ branding }: { branding: Branding }) {
  const { t } = useTranslation();
  const [failed, setFailed] = useState<string | undefined>(undefined);
  const color = branding.primaryColor;
  const ratio = color ? contrastWithWhite(color) : undefined;
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="white-label-preview">
      <h3 className="text-caption text-muted-foreground uppercase">{t('branding.preview')}</h3>
      <div className="flex items-center gap-3">
        {branding.logoUrl && failed !== branding.logoUrl ? (
          <img
            src={branding.logoUrl}
            alt={branding.brandName ?? t('branding.logoAlt')}
            className="h-8 max-w-32 object-contain"
            referrerPolicy="no-referrer"
            onError={() => setFailed(branding.logoUrl)}
          />
        ) : (
          <Sigle className="h-5" />
        )}
        <span className="text-sm font-semibold text-foreground">
          {branding.brandName ?? t('common.appName')}
        </span>
        {color && (
          <span
            className="ml-auto inline-flex h-8 items-center rounded-lg px-3 text-control font-medium text-signal-foreground"
            // Couleur d'un locataire, lue de `GET /style` : une donnée, jamais un littéral du code.
            style={{ backgroundColor: color }}
            data-testid="white-label-swatch"
          >
            {t('branding.sampleButton')}
          </span>
        )}
      </div>
      {ratio !== undefined && ratio < MIN_CONTRAST && (
        <p className="flex items-start gap-2 text-2xs text-warning-text" data-testid="white-label-contrast">
          <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
          {t('branding.lowContrast', { ratio: ratio.toFixed(1), min: MIN_CONTRAST })}
        </p>
      )}
      {failed && failed === branding.logoUrl && (
        <p className="text-2xs text-warning-text" data-testid="white-label-logo-failed">
          {t('branding.logoFailed')}
        </p>
      )}
    </section>
  );
}

/**
 * Le logo se TÉLÉVERSE (PNG ou SVG, 256 Ko) : servi par la console elle-même, il passe la CSP
 * `img-src 'self'` — une URL d'un autre hôte n'est pas affichée. Contrôle de taille et de type avant
 * le réseau ; le backend revalide (et refuse un SVG qui porte un script ou une référence externe).
 */
function LogoUpload({ tenantId, original }: { tenantId: string; original: ContractStyle }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const input = useRef<HTMLInputElement>(null);
  const [problem, setProblem] = useState<string | undefined>(undefined);
  const allowed = useCan('/tenant/admin', { type: 'tenant', id: tenantId });
  const uploaded = isUploadedLogoPath(String(original.metadata?.['logo_url'] ?? ''));
  const done = async (updated: ContractStyle) => {
    toast.success(t('branding.logo.saved'));
    queryClient.setQueryData(styleKeys.style(tenantId), updated);
    await queryClient.invalidateQueries({ queryKey: styleKeys.style(tenantId) });
  };
  const upload = useMutation({ mutationFn: putLogo, onSuccess: done });
  const remove = useMutation({ mutationFn: deleteLogo, onSuccess: done });
  const choose = (file: File | undefined) => {
    setProblem(undefined);
    if (!file) return;
    if (!LOGO_TYPES.some((type) => type === file.type)) return setProblem(t('branding.logo.badType'));
    if (file.size > LOGO_MAX_BYTES) return setProblem(t('branding.logo.tooBig'));
    upload.mutate(file, {
      onError: (error) => setProblem(errorDetail(error) ?? t('branding.logo.failed')),
    });
  };
  return (
    <section className="space-y-2 rounded-xl border bg-surface-1 p-4" data-testid="white-label-logo-upload">
      <h3 className="text-caption text-muted-foreground uppercase">{t('branding.logo.title')}</h3>
      <p className="text-2xs text-subtle-foreground">{t('branding.logo.help')}</p>
      <div className="flex items-center gap-2">
        <input
          ref={input}
          type="file"
          accept={LOGO_TYPES.join(',')}
          className="sr-only"
          aria-label={t('branding.logo.choose')}
          data-testid="white-label-logo-input"
          onChange={(event) => {
            choose(event.target.files?.[0]);
            event.target.value = '';
          }}
        />
        <Button
          type="button"
          variant="secondary"
          size="sm"
          disabled={!allowed || upload.isPending}
          onClick={() => input.current?.click()}
        >
          {t('branding.logo.choose')}
        </Button>
        {uploaded && (
          <Button
            type="button"
            variant="ghost"
            size="sm"
            disabled={!allowed || remove.isPending}
            data-testid="white-label-logo-remove"
            onClick={() => remove.mutate(undefined, { onError: () => setProblem(t('branding.logo.failed')) })}
          >
            {t('branding.logo.remove')}
          </Button>
        )}
      </div>
      {problem && (
        <p className="text-2xs text-danger-text" role="alert" data-testid="white-label-logo-problem">
          {problem}
        </p>
      )}
    </section>
  );
}

/**
 * « Marque blanche » du locataire (F9.11) : nom, logo, couleur principale et thème de connexion —
 * `GET /style` puis `PATCH /style` (JSON Patch). Lecture pour tout membre ; l'édition exige
 * `/tenant/admin` (`ResourceForm` la garde, et le backend aussi). Le thème de connexion est posé par
 * le backend sur le realm Keycloak du locataire.
 */
export function WhiteLabelPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const style = useQuery(styleQuery(tenantId));
  const save = useMutation({
    mutationFn: patchStyle,
    onSuccess: async (updated) => {
      toast.success(t('branding.saved'));
      queryClient.setQueryData(styleKeys.style(tenantId), updated);
      await queryClient.invalidateQueries({ queryKey: styleKeys.style(tenantId) });
    },
  });
  const original: ContractStyle = style.data ?? {};

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5" data-testid="white-label-page">
      <PageHeader title={t('branding.title')} description={t('branding.subtitle', { tenant: tenantId })} />
      {style.isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : style.error ? (
        <ResourceState
          kind={classifyError(style.error)}
          detail={errorDetail(style.error)}
          error={style.error}
        />
      ) : (
        <>
          <Preview branding={brandingOf(original)} />
          <LogoUpload tenantId={tenantId} original={original} />
          <ResourceForm
            // Une nouvelle version du style (après enregistrement) repart de ses valeurs.
            key={original.updated ?? 'initial'}
            mode="edit"
            original={original}
            schema={whiteLabelSchema}
            fields={whiteLabelFields(t)}
            initialValues={whiteLabelValues(original)}
            toPayload={(values) => toWhiteLabelPayload(original, values)}
            onPatch={(operations) => save.mutateAsync(operations)}
            mapServerError={styleServerErrors}
            permission={{ permission: '/tenant/admin', resource: { type: 'tenant', id: tenantId } }}
            testId="white-label-form"
          />
        </>
      )}
    </div>
  );
}
