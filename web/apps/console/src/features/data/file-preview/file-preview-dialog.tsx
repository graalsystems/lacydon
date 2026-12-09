// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { DownloadIcon } from 'lucide-react';
import { useCallback, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Spinner } from '@/components/ui/spinner';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { formatBytes } from '../format';
import type { DownloadSource } from './capped-read';
import { loadPreview, type PreviewFile, type PreviewResult } from './load-preview';
import type { ParquetPreview } from './parquet-preview';
import {
  baseName,
  detectPreviewFormat,
  PREVIEW_LIMITS,
  PREVIEW_ROWS,
  type PreviewFormat,
} from './preview-kind';

/**
 * Aperçu d'un fichier (objet d'un bucket, librairie) dans un dialogue : code et texte, JSON indenté,
 * CSV en tableau, PDF, image, Parquet (schéma + premières lignes). Un type inconnu ou binaire :
 * « aperçu indisponible » et le bouton Télécharger.
 *
 * SÉCURITÉ — le contenu est une donnée utilisateur NON FIABLE :
 * - texte, JSON, CSV, Parquet sont rendus comme des NŒUDS TEXTE React (échappés) ; aucun
 *   `dangerouslySetInnerHTML`, aucun rendu Markdown/HTML/SVG — un `.html` ou un `.svg` montre sa source ;
 * - image : `<img>` sur une URL `blob:` dont le type vient des OCTETS (PNG, JPEG, GIF, WebP) ; un
 *   SVG n'est jamais affiché comme image ;
 * - PDF : cadre sur une URL `blob:` de type `application/pdf` POSÉ par la console (signature `%PDF-`
 *   vérifiée), jamais repris de la réponse ; le navigateur ne peut donc que lancer son lecteur PDF.
 *   Le cadre n'a PAS d'attribut `sandbox` : Chromium refuse d'ouvrir son lecteur PDF dans un cadre
 *   isolé (mesuré le 2026-10-30, Chromium 1243 : `sandbox=""` et `sandbox="allow-scripts"` rendent
 *   la page d'erreur, sans `sandbox` le PDF s'affiche). La CSP de la console autorise `frame-src blob:`
 *   pour lui, et garde `object-src 'none'` (`docker/templates/http-default.conf.template`).
 *
 * TAILLE — jamais plus que le plafond de `PREVIEW_LIMITS` : lecture partielle pour le texte (`Range`), refus
 * AVANT téléchargement au-delà du plafond pour PDF et image, Parquet lu par plages — pied de page puis
 * premiers groupes de lignes, quel que soit le fichier (`load-preview.ts`, `ranged-file.ts`).
 */
export function FilePreviewDialog({
  tenantId,
  file,
  source,
  onOpenChange,
  onDownload,
  testId = 'file-preview',
}: {
  tenantId: string;
  /** `null` = dialogue fermé. */
  file: PreviewFile | null;
  /** Requête de téléchargement du fichier (celle du bouton Télécharger) ; `null` quand fermé. */
  source: DownloadSource | null;
  onOpenChange: (open: boolean) => void;
  onDownload: () => void;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const open = file !== null && source !== null;
  const format = file ? detectPreviewFormat(file.name, file.contentType) : undefined;
  const preview = useQuery({
    queryKey: [tenantId, 'file-preview', source?.url, source?.params, file?.name] as const,
    queryFn: ({ signal }) =>
      loadPreview(file as PreviewFile, format as PreviewFormat, source as DownloadSource, { signal }),
    enabled: open,
    // Jusqu'à 32 Mio en mémoire : rien ne reste en cache une fois le dialogue fermé.
    gcTime: 0,
    staleTime: Infinity,
    retry: false,
  });

  const label = format ? formatLabel(t, format) : '';
  const size =
    file?.size === undefined || file.size === null ? undefined : formatBytes(file.size, i18n.language);

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="flex max-h-[90vh] flex-col sm:max-w-5xl" data-testid={testId}>
        <DialogHeader>
          <DialogTitle className="pr-8 font-mono text-sm break-all">
            {file ? baseName(file.name) : ''}
          </DialogTitle>
          <DialogDescription>
            <span data-testid={`${testId}-format`}>{label}</span>
            {size ? ` · ${size}` : ''}
          </DialogDescription>
        </DialogHeader>
        <div className="min-h-0 flex-1 overflow-auto" data-testid={`${testId}-body`}>
          {preview.isPending ? (
            <div
              className="flex items-center justify-center gap-2 py-14 text-control text-muted-foreground"
              role="status"
              data-testid={`${testId}-loading`}
            >
              <Spinner />
              {t('filePreview.loading')}
            </div>
          ) : preview.isError ? (
            <ResourceState
              kind={classifyError(preview.error)}
              detail={errorDetail(preview.error)}
              error={preview.error}
            />
          ) : (
            <PreviewBody result={preview.data} name={file ? baseName(file.name) : ''} testId={testId} />
          )}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={() => onOpenChange(false)}>
            {t('filePreview.close')}
          </Button>
          <Button onClick={onDownload} data-testid={`${testId}-download`}>
            <DownloadIcon />
            {t('filePreview.download')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function formatLabel(t: TFunction, format: PreviewFormat): string {
  if (format.language) return format.language;
  switch (format.kind) {
    case 'pdf':
      return t('filePreview.formats.pdf');
    case 'image':
      return t('filePreview.formats.image');
    case 'parquet':
      return t('filePreview.formats.parquet');
    case 'text':
      return t('filePreview.plainText');
    default:
      return t('filePreview.unavailable.title');
  }
}

function PreviewBody({ result, name, testId }: { result: PreviewResult; name: string; testId: string }) {
  const { t, i18n } = useTranslation();
  const truncatedNote = (
    <Note testId={`${testId}-truncated`}>
      {t('filePreview.truncated', { size: formatBytes(PREVIEW_LIMITS.text, i18n.language) })}
    </Note>
  );

  switch (result.kind) {
    case 'unavailable':
      return (
        <div data-testid={`${testId}-unavailable`} data-reason={result.reason}>
          <ResourceState
            kind="unavailable"
            title={t('filePreview.unavailable.title')}
            description={t(`filePreview.unavailable.${result.reason}`, {
              limit: result.limit === undefined ? '' : formatBytes(result.limit, i18n.language),
            })}
          />
        </div>
      );
    case 'text':
    case 'json':
      return (
        <div className="space-y-2">
          {result.kind === 'json' && !result.pretty && !result.truncated && !result.empty && (
            <Note testId={`${testId}-json-invalid`}>{t('filePreview.jsonInvalid')}</Note>
          )}
          {result.truncated && truncatedNote}
          {result.empty ? (
            <Note testId={`${testId}-empty`}>{t('filePreview.empty')}</Note>
          ) : (
            <CodeBlock code={result.text} maxHeight="max-h-[60vh]" data-testid={`${testId}-text`} />
          )}
        </div>
      );
    case 'csv':
      return (
        <div className="space-y-2">
          {result.truncated && truncatedNote}
          <Note>
            {t('filePreview.delimiter', {
              delimiter: result.delimiter === '\t' ? t('filePreview.tab') : result.delimiter,
            })}
            {result.more || result.truncated
              ? ` · ${t('filePreview.rowsShown', { count: result.rows.length })}`
              : ''}
          </Note>
          <DataTable header={result.header} rows={result.rows} testId={`${testId}-csv`} />
        </div>
      );
    case 'pdf':
      return <PdfFrame blob={result.blob} name={name} testId={testId} />;
    case 'image':
      return <ImageView blob={result.blob} name={name} testId={testId} />;
    case 'parquet':
      return <ParquetView parquet={result.parquet} transfer={result.transfer} testId={testId} />;
  }
}

function Note({ children, testId }: { children: ReactNode; testId?: string }) {
  return (
    <p className="text-2xs text-muted-foreground" {...(testId ? { 'data-testid': testId } : {})}>
      {children}
    </p>
  );
}

/**
 * Pose une URL `blob:` sur l'élément le temps qu'il est monté, et la révoque à son retrait : une
 * fonction de nettoyage de `ref` (React 19), sans état ni effet — un `useEffect` + `setState` rendrait
 * deux fois, et le double montage du mode strict révoquerait une URL encore affichée.
 */
function useBlobSource<T extends HTMLIFrameElement | HTMLImageElement>(blob: Blob) {
  return useCallback(
    (node: T | null) => {
      if (!node) return;
      const url = URL.createObjectURL(blob);
      node.src = url;
      return () => URL.revokeObjectURL(url);
    },
    [blob],
  );
}

function PdfFrame({ blob, name, testId }: { blob: Blob; name: string; testId: string }) {
  const { t } = useTranslation();
  const attach = useBlobSource<HTMLIFrameElement>(blob);
  // Pas de `sandbox` : voir l'en-tête du fichier (Chromium n'ouvre pas son lecteur PDF dans un cadre isolé).
  return (
    <iframe
      ref={attach}
      title={t('filePreview.pdfFrame', { name })}
      referrerPolicy="no-referrer"
      className="h-[65vh] w-full rounded-lg border bg-surface-1"
      data-testid={`${testId}-pdf`}
    />
  );
}

function ImageView({ blob, name, testId }: { blob: Blob; name: string; testId: string }) {
  const attach = useBlobSource<HTMLImageElement>(blob);
  return (
    <div className="flex justify-center rounded-lg border bg-surface-1 p-3">
      <img
        ref={attach}
        alt={name}
        referrerPolicy="no-referrer"
        className="max-h-[60vh] max-w-full object-contain"
        data-testid={`${testId}-image`}
      />
    </div>
  );
}

function DataTable({ header, rows, testId }: { header: string[]; rows: string[][]; testId: string }) {
  const { t } = useTranslation();
  const width = Math.max(header.length, ...rows.map((row) => row.length));
  const columns = Array.from({ length: width }, (_, index) => header[index] ?? `#${index + 1}`);
  return (
    <div className="max-h-[60vh] overflow-auto rounded-lg border" data-testid={testId}>
      <Table>
        <TableHeader className="sticky top-0 bg-surface-2">
          <TableRow>
            {columns.map((column, index) => (
              <TableHead key={index} className="font-mono text-2xs whitespace-nowrap">
                {column}
              </TableHead>
            ))}
          </TableRow>
        </TableHeader>
        <TableBody>
          {rows.length === 0 ? (
            <TableRow>
              <TableCell colSpan={width || 1} className="text-muted-foreground">
                {t('filePreview.parquet.noRows')}
              </TableCell>
            </TableRow>
          ) : (
            rows.map((row, rowIndex) => (
              <TableRow key={rowIndex}>
                {columns.map((_column, index) => (
                  <TableCell key={index} className="font-mono text-2xs whitespace-nowrap">
                    {row[index] ?? ''}
                  </TableCell>
                ))}
              </TableRow>
            ))
          )}
        </TableBody>
      </Table>
    </div>
  );
}

function ParquetView({
  parquet,
  transfer,
  testId,
}: {
  parquet: ParquetPreview;
  transfer?: { read: number; size: number; requests: number } | undefined;
  testId: string;
}) {
  const { t, i18n } = useTranslation();
  const number = (value: number) => value.toLocaleString(i18n.language);
  const bytes = (value: number) => formatBytes(value, i18n.language);
  return (
    <div className="space-y-4" data-testid={`${testId}-parquet`}>
      <Note>
        {t('filePreview.parquet.summary', {
          rows: number(parquet.totalRows),
          columns: number(parquet.columns.length),
          groups: number(parquet.rowGroups),
        })}
        {parquet.createdBy ? ` · ${t('filePreview.parquet.createdBy', { tool: parquet.createdBy })}` : ''}
      </Note>
      {transfer && (
        <Note testId={`${testId}-parquet-transfer`}>
          {t('filePreview.parquet.partialRead', {
            read: bytes(transfer.read),
            size: bytes(transfer.size),
            requests: number(transfer.requests),
          })}
        </Note>
      )}
      <section className="space-y-2">
        <h3 className="text-caption text-muted-foreground uppercase">{t('filePreview.parquet.schema')}</h3>
        <div className="overflow-auto rounded-lg border" data-testid={`${testId}-parquet-schema`}>
          <Table>
            <TableHeader className="bg-surface-2">
              <TableRow>
                <TableHead>{t('filePreview.parquet.column')}</TableHead>
                <TableHead>{t('filePreview.parquet.type')}</TableHead>
                <TableHead>{t('filePreview.parquet.nullable')}</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {parquet.columns.map((column) => (
                <TableRow key={column.name}>
                  <TableCell className="font-mono text-xs">{column.name}</TableCell>
                  <TableCell className="font-mono text-2xs text-muted-foreground">{column.type}</TableCell>
                  <TableCell className="text-2xs text-muted-foreground">
                    {column.nullable ? t('filePreview.parquet.yes') : t('filePreview.parquet.no')}
                  </TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      </section>
      <section className="space-y-2">
        <h3 className="text-caption text-muted-foreground uppercase">{t('filePreview.parquet.data')}</h3>
        {parquet.unreadableCodecs.length > 0 ? (
          <p className="text-control text-warning-text" data-testid={`${testId}-parquet-codec`}>
            {t('filePreview.parquet.codec', { codecs: parquet.unreadableCodecs.join(', ') })}
          </p>
        ) : parquet.rowsTooLarge !== undefined ? (
          <p className="text-control text-warning-text" data-testid={`${testId}-parquet-too-large`}>
            {t('filePreview.parquet.rowGroupTooLarge', {
              size: bytes(parquet.rowsTooLarge),
              limit: bytes(PREVIEW_LIMITS.parquet),
            })}
          </p>
        ) : (
          <>
            {parquet.totalRows > parquet.rows.length && (
              <Note>
                {t('filePreview.rowsShown', { count: Math.min(PREVIEW_ROWS, parquet.rows.length) })}
              </Note>
            )}
            <DataTable
              header={parquet.columns.map((column) => column.name)}
              rows={parquet.rows}
              testId={`${testId}-parquet-rows`}
            />
          </>
        )}
      </section>
    </div>
  );
}
