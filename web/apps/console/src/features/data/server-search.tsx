// SPDX-License-Identifier: Apache-2.0
import { SearchIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';

/**
 * A SERVER search field (`?search=` of a contract operation), placed in the
 * `serverFilters` slot of `ResourceListPage` or above a list: it applies on validation
 * (Enter, or the button), not on each keystroke — like `AuditActionFiltersBar`. Texts already translated.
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
