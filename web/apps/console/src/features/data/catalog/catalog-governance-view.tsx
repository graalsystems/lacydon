// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ArchiveIcon, BadgeCheckIcon, UserIcon, UsersIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { ResourceForm, ResourceState } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import {
  catalogKeys,
  entryUrl,
  patchCatalogEntry,
  principalKey,
  type CatalogPath,
  type CatalogPrincipal,
  type Certification,
  type ContractCatalogField,
  type ContractCatalogTable,
  type GlossaryTermRef,
} from './catalog-api';
import {
  fieldGovernanceDefaults,
  fieldGovernanceFields,
  fieldGovernanceSchema,
  governanceDefaults,
  governanceFields,
  governanceSchema,
  toFieldGovernancePayload,
  toGovernancePayload,
  type PrincipalOption,
} from './catalog-governance';
import { glossaryHref, glossaryTermsQuery } from './glossary-api';
import { usePrincipalOptions } from './use-principal-options';

/**
 * Rendu et édition de la gouvernance d'une table ou d'une colonne (2026-10-19) : propriétaire,
 * stewards, tags, certification, termes de glossaire, classification. Les éditions passent par
 * `ResourceForm` (JSON Patch) et le droit `/catalog/edit` sur l'entrée.
 */

export function PrincipalLabel({
  principal,
  options,
}: {
  principal: CatalogPrincipal | undefined;
  options: PrincipalOption[];
}) {
  const { t } = useTranslation();
  if (!principal)
    return <span className="text-muted-foreground">{t('catalogTable.governance.noOwner')}</span>;
  const Icon = principal.type === 'group' ? UsersIcon : UserIcon;
  const known = options.find((option) => option.key === principalKey(principal));
  return (
    <span className="inline-flex items-center gap-1.5" data-principal={principalKey(principal)}>
      <Icon className="size-3.5 text-muted-foreground" aria-hidden />
      <span className="sr-only">{t(`catalogTable.governance.principal.${principal.type}`)}</span>
      {known ? known.label : <span className="font-mono text-xs">{principal.id}</span>}
    </span>
  );
}

export function TagChips({ tags, testId }: { tags: string[] | undefined; testId?: string }) {
  if (!tags?.length) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex flex-wrap justify-end gap-1" {...(testId ? { 'data-testid': testId } : {})}>
      {tags.map((tag) => (
        <span
          key={tag}
          className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
        >
          {tag}
        </span>
      ))}
    </span>
  );
}

export function GlossaryTermChips({
  tenantId,
  terms,
}: {
  tenantId: string;
  terms: GlossaryTermRef[] | undefined;
}) {
  if (!terms?.length) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex flex-wrap justify-end gap-1.5" data-testid="catalog-glossary-terms">
      {terms.map((term) =>
        term.id ? (
          <Link
            key={term.id}
            to={glossaryHref.term(tenantId, term.id)}
            className="text-control text-signal-text underline underline-offset-4 hover:text-foreground"
          >
            {term.name ?? term.id}
          </Link>
        ) : null,
      )}
    </span>
  );
}

/** Certifiée (succès) ou dépréciée (avertissement), avec son icône : la couleur n'est jamais seule. */
export function CertificationBadge({ status }: { status: Certification | string | undefined }) {
  const { t } = useTranslation();
  if (status === 'certified')
    return (
      <Badge variant="success" data-certification="certified">
        <BadgeCheckIcon aria-hidden />
        {t('catalogTable.certification.certified')}
      </Badge>
    );
  if (status === 'deprecated')
    return (
      <Badge variant="warning" data-certification="deprecated">
        <ArchiveIcon aria-hidden />
        {t('catalogTable.certification.deprecated')}
      </Badge>
    );
  return null;
}

const CLASSIFICATION_VARIANTS = {
  public: 'secondary',
  internal: 'info',
  confidential: 'warning',
  sensitive: 'warning',
  pii: 'destructive',
} as const;

export function ClassificationBadge({ value }: { value: string | undefined }) {
  const { t } = useTranslation();
  if (!value || !(value in CLASSIFICATION_VARIANTS)) return <span className="text-muted-foreground">—</span>;
  const key = value as keyof typeof CLASSIFICATION_VARIANTS;
  return (
    <Badge variant={CLASSIFICATION_VARIANTS[key]} data-classification={key}>
      {t(`catalogTable.classification.${key}`)}
    </Badge>
  );
}

/** Dialogue « Modifier la gouvernance » d'une table. */
export function GovernanceDialog({
  open,
  onOpenChange,
  tenantId,
  path,
  table,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  tenantId: string;
  path: CatalogPath;
  table: ContractCatalogTable;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const principals = usePrincipalOptions(tenantId, open);
  const terms = useQuery({ ...glossaryTermsQuery(tenantId), enabled: open });
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-2xl" data-testid="catalog-governance-dialog">
        <DialogHeader>
          <DialogTitle>{t('catalogTable.governance.editTitle')}</DialogTitle>
          <DialogDescription>{t('catalogTable.governance.editDescription')}</DialogDescription>
        </DialogHeader>
        {terms.isPending ? (
          <ResourceState kind="loading" rows={4} />
        ) : (
          <ResourceForm
            mode="edit"
            original={table}
            schema={governanceSchema(terms.data ?? [])}
            fields={governanceFields(t, principals, terms.data ?? [])}
            initialValues={governanceDefaults(table)}
            toPayload={(values) => toGovernancePayload(table, values, terms.data ?? [])}
            onPatch={async (operations: JsonPatchOperation[]) => {
              await patchCatalogEntry(path, operations);
              toast.success(t('data.common.saved'));
              onOpenChange(false);
              await queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) });
            }}
            onCancel={() => onOpenChange(false)}
            permission={{
              permission: '/catalog/edit',
              resource: { type: 'catalog', id: table.id ?? entryUrl(path) },
            }}
            testId="catalog-governance-form"
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

/** Dialogue d'édition d'une colonne : description, classification, tags. */
export function FieldGovernanceDialog({
  tenantId,
  path,
  field,
  onClose,
}: {
  tenantId: string;
  path: Extract<CatalogPath, { level: 'field' }>;
  field: ContractCatalogField;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent data-testid="catalog-field-dialog">
        <DialogHeader>
          <DialogTitle>
            {t('catalogTable.columns.editTitle', { name: field.technical_name ?? path.field })}
          </DialogTitle>
          <DialogDescription>{t('catalogTable.columns.editDescription')}</DialogDescription>
        </DialogHeader>
        <ResourceForm
          mode="edit"
          original={field}
          schema={fieldGovernanceSchema}
          fields={fieldGovernanceFields(t)}
          initialValues={fieldGovernanceDefaults(field)}
          toPayload={(values) => toFieldGovernancePayload(field, values)}
          onPatch={async (operations: JsonPatchOperation[]) => {
            await patchCatalogEntry(path, operations);
            toast.success(t('data.common.saved'));
            onClose();
            await queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) });
          }}
          onCancel={onClose}
          permission={{
            permission: '/catalog/edit',
            resource: { type: 'catalog', id: field.id ?? entryUrl(path) },
          }}
          testId="catalog-field-form"
        />
      </DialogContent>
    </Dialog>
  );
}
