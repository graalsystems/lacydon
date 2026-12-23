// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { citedNumbers, splitCitations } from './citations';
import { RagAnswerView } from './rag-answer';

describe('citations of a sourced answer', () => {
  const known = new Set([1, 2, 3]);

  it('[1], [2, 3] and [1][3] become references; the surrounding text is kept', () => {
    expect(splitCitations('Isoler le départ [1]. Puis réalimenter [2, 3] ou [1][3].', known)).toEqual([
      { kind: 'text', text: 'Isoler le départ ' },
      { kind: 'cite', n: 1 },
      { kind: 'text', text: '. Puis réalimenter ' },
      { kind: 'cite', n: 2 },
      { kind: 'cite', n: 3 },
      { kind: 'text', text: ' ou ' },
      { kind: 'cite', n: 1 },
      { kind: 'cite', n: 3 },
      { kind: 'text', text: '.' },
    ]);
  });

  it('a number without a returned source stays text: the console does not invent a link', () => {
    expect(splitCitations('Voir [9] et [2, 9].', known)).toEqual([
      { kind: 'text', text: 'Voir [9] et [2, 9].' },
    ]);
    expect(splitCitations('Tableau [a] et crochets [].', known)).toEqual([
      { kind: 'text', text: 'Tableau [a] et crochets [].' },
    ]);
  });

  it('cited numbers, in order, without duplicates', () => {
    expect(citedNumbers(splitCitations('[2] puis [1] puis [2]', known))).toEqual([2, 1]);
  });

  it('rendering: each [n] is a button to its source, cited sources are marked', () => {
    renderWithProviders(
      <RagAnswerView
        answer={{
          answer: 'Isoler le départ en défaut [1], puis prévenir la permanence [2]. Voir aussi [7].',
          model: 'mistral-small',
          cited: [1, 2],
          usage: { total_tokens: 1640 },
          sources: [
            { n: 1, title: 'Procédure incident', content: 'Isoler le départ…', score: 0.91 },
            { n: 2, title: 'Procédure incident', content: 'Prévenir…', score: 0.84 },
            { n: 3, title: 'Charte IA', content: 'Les modèles…', score: 0.4 },
          ],
        }}
      />,
    );
    expect(screen.getByTestId('rag-answer-cite-1')).toBeTruthy();
    expect(screen.getByTestId('rag-answer-cite-2')).toBeTruthy();
    // [7] is not a returned source: text, not a button.
    expect(screen.queryByTestId('rag-answer-cite-7')).toBeNull();
    expect(screen.getByTestId('rag-answer-text').textContent).toContain('[7]');
    expect(screen.getByTestId('rag-answer-source-1').getAttribute('data-cited')).toBe('true');
    expect(screen.getByTestId('rag-answer-source-3').getAttribute('data-cited')).toBe('false');
    fireEvent.click(screen.getByTestId('rag-answer-cite-2'));
    expect(screen.getByTestId('rag-answer-source-2').className).toContain('ring-2');
  });
});
