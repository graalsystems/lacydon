// SPDX-License-Identifier: Apache-2.0
/**
 * A sourced answer (`POST /rag/indexes/{id}/chat`) cites its excerpts by number: `[1]`,
 * `[2, 3]`, `[1][4]`. The screen replaces each KNOWN number with a link to the excerpt; a number
 * that matches no returned source stays text (the model may hallucinate a `[9]`, the
 * console does not invent a link for it).
 */
export type AnswerPart = { kind: 'text'; text: string } | { kind: 'cite'; n: number };

const CITATION = /\[(\d{1,3}(?:\s*[,;]\s*\d{1,3})*)\]/gu;

export function splitCitations(answer: string, known: ReadonlySet<number>): AnswerPart[] {
  const parts: AnswerPart[] = [];
  let last = 0;
  const pushText = (text: string) => {
    if (!text) return;
    const previous = parts.at(-1);
    if (previous?.kind === 'text') previous.text += text;
    else parts.push({ kind: 'text', text });
  };
  for (const match of answer.matchAll(CITATION)) {
    const start = match.index;
    const numbers = (match[1] ?? '').split(/[,;]/u).map((value) => Number(value.trim()));
    pushText(answer.slice(last, start));
    if (numbers.every((n) => known.has(n))) {
      for (const n of numbers) parts.push({ kind: 'cite', n });
    } else {
      pushText(match[0]);
    }
    last = start + match[0].length;
  }
  pushText(answer.slice(last));
  return parts;
}

/** Numbers actually cited in the text (in order of appearance, no duplicates). */
export function citedNumbers(parts: readonly AnswerPart[]): number[] {
  const out: number[] = [];
  for (const part of parts) if (part.kind === 'cite' && !out.includes(part.n)) out.push(part.n);
  return out;
}
