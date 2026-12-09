// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { ansiClassName, parseAnsi, stripAnsi } from './ansi';
import { findMatches, splitByMatches } from './search';

const ESC = '\u001b';

describe('parseAnsi', () => {
  it('découpe les couleurs et remet à zéro', () => {
    const { segments } = parseAnsi(`${ESC}[32mINFO${ESC}[0m démarrage`);
    expect(segments).toEqual([
      { text: 'INFO', style: { fg: 'green' } },
      { text: ' démarrage', style: {} },
    ]);
  });

  it('gère gras, couleurs vives et 256 couleurs', () => {
    const { segments } = parseAnsi(`${ESC}[1;91mERR${ESC}[22m ${ESC}[38;5;4mbleu`);
    expect(segments[0]).toEqual({ text: 'ERR', style: { bold: true, fg: 'bright-red' } });
    expect(segments[2]).toEqual({ text: 'bleu', style: { bold: false, dim: false, fg: 'blue' } });
  });

  it('ignore le truecolor et les séquences non SGR', () => {
    const { segments } = parseAnsi(`${ESC}[38;2;255;0;0mrouge${ESC}[K!`);
    expect(segments.map((s) => s.text).join('')).toBe('rouge!');
    expect(segments[0]?.style.fg).toBeUndefined();
  });

  it('propage le style entre lignes', () => {
    const first = parseAnsi(`${ESC}[33mdébut`);
    const second = parseAnsi('suite', first.state);
    expect(second.segments[0]?.style.fg).toBe('yellow');
  });

  it('produit des classes de tokens uniquement', () => {
    expect(ansiClassName({ fg: 'red', bold: true })).toBe('text-ansi-red font-semibold');
    expect(stripAnsi(`${ESC}[31mx${ESC}[0m`)).toBe('x');
  });
});

describe('recherche', () => {
  it('trouve toutes les occurrences sans tenir compte de la casse', () => {
    expect(findMatches(['Stage 1', 'stage 2 STAGE'], 'stage')).toEqual([
      { line: 0, start: 0, end: 5 },
      { line: 1, start: 0, end: 5 },
      { line: 1, start: 8, end: 13 },
    ]);
  });

  it('coupe un segment autour des correspondances', () => {
    const pieces = splitByMatches('abcdef', 10, [{ start: 11, end: 13, current: true }]);
    expect(pieces.map((p) => [p.text, p.match])).toEqual([
      ['a', 'none'],
      ['bc', 'current'],
      ['def', 'none'],
    ]);
  });
});
