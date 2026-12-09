// SPDX-License-Identifier: Apache-2.0
import { XIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import {
  AUDIT_ACTORS,
  AUDIT_KINDS,
  EMPTY_FILTERS,
  PERIODS,
  periodStart,
  type AuditFilterValues,
} from './audit-actions-api';

/**
 * Barre de filtres SERVEUR du journal d'audit, posée dans l'emplacement `serverFilters` de
 * `ResourceListPage` (les `filters` du pattern filtrent en mémoire la page chargée, or ceux-ci
 * partent dans la requête : `GET /audit/actions?actor=…&kind=…&result=…`). L'état reste à
 * l'écran ; composée uniquement de primitives `components/ui`.
 *
 * La période est convertie en instant au moment où on la CHOISIT (`from`), pas à chaque rendu :
 * sinon la clé de requête changerait à chaque seconde.
 */
const ALL = 'all';

export function AuditActionFiltersBar({
  values,
  onChange,
}: {
  values: AuditFilterValues;
  onChange: (values: AuditFilterValues) => void;
}) {
  const { t } = useTranslation();
  // Les champs libres s'appliquent à la validation (Entrée ou perte de focus), pas à chaque frappe.
  const [draft, setDraft] = useState({
    action: values.action,
    project: values.project,
    principal: values.principal,
  });
  const commit = () => onChange({ ...values, ...draft });
  const active = JSON.stringify(values) !== JSON.stringify(EMPTY_FILTERS);

  const textField = (key: 'action' | 'project' | 'principal') => (
    <Input
      value={draft[key]}
      onChange={(event) => setDraft((current) => ({ ...current, [key]: event.target.value }))}
      onBlur={commit}
      onKeyDown={(event) => {
        if (event.key === 'Enter') commit();
      }}
      placeholder={t(`security.auditActions.filters.${key}Placeholder`)}
      aria-label={t(`security.auditActions.filters.${key}`)}
      className="h-7 w-44 text-xs"
      data-testid={`audit-actions-filter-${key}`}
    />
  );

  return (
    <div className="flex flex-wrap items-center gap-2" data-testid="audit-actions-filters">
      <Select
        value={values.period}
        onValueChange={(value) => {
          const period = PERIODS.find((candidate) => candidate === value) ?? 'all';
          onChange({ ...values, period, from: periodStart(period, new Date()) });
        }}
      >
        <SelectTrigger
          size="sm"
          className="h-7 w-auto min-w-36"
          aria-label={t('security.auditActions.filters.period')}
          data-testid="audit-actions-filter-period"
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {PERIODS.map((period) => (
            <SelectItem key={period} value={period}>
              {t(`security.auditActions.periods.${period}`)}
            </SelectItem>
          ))}
        </SelectContent>
      </Select>
      <Select
        value={values.actor}
        onValueChange={(value) =>
          onChange({ ...values, actor: AUDIT_ACTORS.find((actor) => actor === value) ?? 'all' })
        }
      >
        <SelectTrigger
          size="sm"
          className="h-7 w-auto min-w-36"
          aria-label={t('security.auditActions.filters.actor')}
          data-testid="audit-actions-filter-actor"
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          <SelectItem value={ALL}>{t('security.auditActions.filters.allActors')}</SelectItem>
          {AUDIT_ACTORS.map((actor) => (
            <SelectItem key={actor} value={actor}>
              {t(`security.auditActions.actors.${actor}`)}
            </SelectItem>
          ))}
        </SelectContent>
      </Select>
      <Select
        value={values.kind}
        onValueChange={(value) =>
          onChange({ ...values, kind: AUDIT_KINDS.find((kind) => kind === value) ?? 'all' })
        }
      >
        <SelectTrigger
          size="sm"
          className="h-7 w-auto min-w-36"
          aria-label={t('security.auditActions.filters.kind')}
          data-testid="audit-actions-filter-kind"
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          <SelectItem value={ALL}>{t('security.auditActions.filters.allKinds')}</SelectItem>
          {AUDIT_KINDS.map((kind) => (
            <SelectItem key={kind} value={kind}>
              {t(`security.auditActions.accessKinds.${kind}`)}
            </SelectItem>
          ))}
        </SelectContent>
      </Select>
      <Select
        value={values.result}
        onValueChange={(value) =>
          onChange({ ...values, result: value === 'ALLOWED' || value === 'DENIED' ? value : 'all' })
        }
      >
        <SelectTrigger
          size="sm"
          className="h-7 w-auto min-w-36"
          aria-label={t('security.auditActions.filters.result')}
          data-testid="audit-actions-filter-result"
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          <SelectItem value={ALL}>{t('security.auditActions.filters.allResults')}</SelectItem>
          <SelectItem value="ALLOWED">{t('security.auditActions.results.ALLOWED')}</SelectItem>
          <SelectItem value="DENIED">{t('security.auditActions.results.DENIED')}</SelectItem>
        </SelectContent>
      </Select>
      {textField('action')}
      {textField('project')}
      {textField('principal')}
      {active && (
        <Button
          variant="ghost"
          size="sm"
          onClick={() => {
            setDraft({ action: '', project: '', principal: '' });
            onChange(EMPTY_FILTERS);
          }}
          data-testid="audit-actions-filters-clear"
        >
          <XIcon />
          {t('patterns.list.clearFilters')}
        </Button>
      )}
    </div>
  );
}
