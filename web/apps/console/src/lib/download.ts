// SPDX-License-Identifier: Apache-2.0
/**
 * Délai avant de libérer l'URL d'objet d'un téléchargement. `anchor.click()` ne fait que DEMANDER
 * le téléchargement : Firefox et Safari lisent l'URL après le retour de `click()`, et une
 * révocation synchrone y annule le fichier ou le rend vide. 40 s, comme FileSaver.js : assez pour
 * que le navigateur ait ouvert le blob, sans garder la mémoire indéfiniment.
 */
export const REVOKE_DELAY_MS = 40_000;

/**
 * Propose `blob` au téléchargement sous `filename`. L'ancre est attachée au document le temps du
 * clic (certains navigateurs ignorent le clic d'une ancre détachée), et l'URL d'objet n'est
 * révoquée qu'après {@link REVOKE_DELAY_MS}.
 *
 * Limite : le blob est déjà ENTIER en mémoire quand on l'appelle. C'est le prix d'un appel porteur
 * du jeton (un lien direct n'enverrait pas l'en-tête `Authorization`) ; un gros objet pèse donc de
 * tout son poids sur l'onglet.
 */
export function saveBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  anchor.rel = 'noopener';
  anchor.hidden = true;
  document.body.append(anchor);
  try {
    anchor.click();
  } finally {
    anchor.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), REVOKE_DELAY_MS);
  }
}
