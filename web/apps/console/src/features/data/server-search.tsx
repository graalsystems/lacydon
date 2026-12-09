// SPDX-License-Identifier: Apache-2.0
import { SearchIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';

/**
 * Un champ de recherche SERVEUR (`?search=` d'une opération du contrat), posé dans l'emplacement
 * `serverFilters` de `ResourceListPage` ou au-dessus d'une liste : il s'applique à la validation
 * (Entrée, ou le bouton), pas à chaque frappe — comme `AuditActionFiltersBar`. Textes déjà traduits.
 */
export function ServerSearch({
  value,
  onSearch,
  placeholder,
  submitLabel,
  clearLabel,
  testId,
}: {
  value: string;
  onSearch: (value: string) => void;
  placeholder: string;
  submitLabel: string;
  clearLabel: string;
  testId: string;
}) {
  const [draft, setDraft] = useState(value);
  return (
    <form
      role="search"
      className="flex items-center gap-2"
      onSubmit={(event) => {
        event.preventDefault();
        onSearch(draft.trim());
      }}
      data-testid={testId}
    >
      <Input
        value={draft}
        onChange={(event) => setDraft(event.target.value)}
        placeholder={placeholder}
        aria-label={placeholder}
        className="h-7 w-72 text-xs"
        data-testid={`${testId}-input`}
      />
      <Button type="submit" size="sm" variant="outline" data-testid={`${testId}-submit`}>
        <SearchIcon />
        {submitLabel}
      </Button>
      {value && (
        <Button
          type="button"
          size="sm"
          variant="ghost"
          onClick={() => {
            setDraft('');
            onSearch('');
          }}
          data-testid={`${testId}-clear`}
        >
          <XIcon />
          {clearLabel}
        </Button>
      )}
    </form>
  );
}
