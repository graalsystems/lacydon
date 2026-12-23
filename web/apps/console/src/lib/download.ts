// SPDX-License-Identifier: Apache-2.0
/**
 * Delay before releasing the object URL of a download. `anchor.click()` only REQUESTS
 * the download: Firefox and Safari read the URL after `click()` returns, and a
 * synchronous revocation there cancels the file or makes it empty. 40 s, like FileSaver.js: enough for
 * the browser to have opened the blob, without keeping the memory indefinitely.
 */
export const REVOKE_DELAY_MS = 40_000;

/**
 * Offers `blob` for download under `filename`. The anchor is attached to the document for the duration of
 * the click (some browsers ignore the click of a detached anchor), and the object URL is
 * revoked only after {@link REVOKE_DELAY_MS}.
 *
 * Limitation: the blob is already ENTIRELY in memory when this is called. That is the price of a call carrying
 * the token (a direct link would not send the `Authorization` header); a large object therefore weighs
 * with all its weight on the tab.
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
