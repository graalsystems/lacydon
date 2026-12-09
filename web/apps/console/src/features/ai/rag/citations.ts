// SPDX-License-Identifier: Apache-2.0
/**
 * Une réponse sourcée (`POST /rag/indexes/{id}/chat`) cite ses extraits par leur numéro : `[1]`,
 * `[2, 3]`, `[1][4]`. L'écran remplace chaque numéro CONNU par un lien vers l'extrait ; un numéro
 * qui ne correspond à aucune source rendue reste du texte (le modèle peut halluciner un `[9]`, la
 * console ne l'invente pas en lien).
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

/** Numéros effectivement cités dans le texte (dans l'ordre d'apparition, sans doublon). */
export function citedNumbers(parts: readonly AnswerPart[]): number[] {
  const out: number[] = [];
  for (const part of parts) if (part.kind === 'cite' && !out.includes(part.n)) out.push(part.n);
  return out;
}
