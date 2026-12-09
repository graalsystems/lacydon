// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';

const ALL = 'all';

/**
 * Filtre SERVEUR par statut (`GET /invoices?status=`, `GET /transactions?status=`), posé dans
 * l'emplacement `serverFilters` de `ResourceListPage` : il change la requête, pas la page chargée.
 * `''` = tous les statuts (le paramètre n'est alors pas envoyé).
 */
export function StatusFilter({
  value,
  onChange,
  options,
  labelOf,
  label,
  testId,
}: {
  value: string;
  onChange: (value: string) => void;
  options: readonly string[];
  labelOf: (value: string) => string;
  label: string;
  testId: string;
}) {
  const { t } = useTranslation();
  return (
    <Select value={value || ALL} onValueChange={(next) => onChange(next === ALL ? '' : next)}>
      <SelectTrigger size="sm" className="h-7 w-auto min-w-36" aria-label={label} data-testid={testId}>
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        <SelectItem value={ALL}>{t('billing.common.allStatuses')}</SelectItem>
        {options.map((option) => (
          <SelectItem key={option} value={option}>
            {labelOf(option)}
          </SelectItem>
        ))}
      </SelectContent>
    </Select>
  );
}
