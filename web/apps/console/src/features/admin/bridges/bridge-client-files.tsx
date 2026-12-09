// SPDX-License-Identifier: Apache-2.0
import { DownloadIcon, FileCodeIcon, KeyRoundIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { saveBlob } from '@/lib/download';
import { YARN_METADATA, type ContractBridge } from './bridge-api';
import { clientFiles, S3_FILE, s3Blob, TOKEN_FILE, tokenBlob, xmlBlob } from './bridge-files';

/** Les commandes d'un poste client : code, pas texte d'interface (comme la commande d'un appareil). */
function usageCommands(bucket: string) {
  const target = bucket || '<bucket>';
  return [
    'mkdir -p graal-conf',
    `mv core-site.xml yarn-site.xml mapred-site.xml ${TOKEN_FILE} ${S3_FILE} graal-conf/`,
    'export HADOOP_CONF_DIR="$PWD/graal-conf"',
    `export HADOOP_TOKEN_FILE_LOCATION="$PWD/graal-conf/${TOKEN_FILE}"`,
    `set -a; . graal-conf/${S3_FILE}; set +a`,
    `hadoop jar hadoop-mapreduce-examples-3.4.3.jar wordcount s3a://${target}/input s3a://${target}/output`,
  ].join('\n');
}

/**
 * Onglet « Fichiers client » d'un pont (ADR 0054) : les trois XML à poser dans `HADOOP_CONF_DIR`
 * et le fichier de jetons à désigner par `HADOOP_TOKEN_FILE_LOCATION`. Le fichier de jetons n'est
 * rendu par le serveur qu'à qui peut modifier le pont et utiliser son identité : sinon, l'écran le
 * dit au lieu de proposer un bouton. Les clés S3 du bucket (`graal-s3.env`) suivent le jeton, si
 * l'identité du pont y a droit : téléchargées, jamais affichées.
 */
export function BridgeClientFiles({ bridge }: { bridge: ContractBridge }) {
  const { t } = useTranslation();
  const files = clientFiles(bridge.configuration);
  const named = bridge.metadata?.[YARN_METADATA.bucket];
  const bucket = typeof named === 'string' ? named : '';
  const isYarn = bridge.type === 'yarn';

  const downloadToken = (base64: string) => {
    const blob = tokenBlob(base64);
    if (!blob) {
      toast.error(t('admin.bridges.files.tokenInvalid'));
      return;
    }
    saveBlob(blob, TOKEN_FILE);
  };

  if (files.xml.length === 0 && !files.token && !files.s3 && files.others.length === 0)
    return (
      <p className="text-control text-muted-foreground" data-testid="bridge-client-files-empty">
        {t('admin.bridges.files.empty')}
      </p>
    );

  return (
    <div className="max-w-3xl space-y-5" data-testid="bridge-client-files">
      {(files.xml.length > 0 || isYarn) && (
        <section className="space-y-3 rounded-xl border bg-surface-1 p-4">
          <h2 className="text-sm font-medium text-foreground">{t('admin.bridges.files.title')}</h2>
          <ul className="divide-y">
            {files.xml.map((file) => (
              <li key={file.name} className="flex items-center justify-between gap-3 py-2">
                <span className="inline-flex items-center gap-2 font-mono text-xs text-foreground">
                  <FileCodeIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
                  {file.name}
                </span>
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => saveBlob(xmlBlob(file.content), file.name)}
                  data-testid={`bridge-download-${file.name}`}
                >
                  <DownloadIcon />
                  {t('admin.bridges.files.download')}
                </Button>
              </li>
            ))}
            {isYarn && (
              <li className="space-y-1 py-2">
                <div className="flex items-center justify-between gap-3">
                  <span className="inline-flex items-center gap-2 font-mono text-xs text-foreground">
                    <KeyRoundIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
                    {TOKEN_FILE}
                  </span>
                  {files.token && (
                    <Button
                      variant="outline"
                      size="sm"
                      onClick={() => downloadToken(files.token!)}
                      data-testid="bridge-download-tokens"
                    >
                      <DownloadIcon />
                      {t('admin.bridges.files.download')}
                    </Button>
                  )}
                </div>
                <p
                  className="text-2xs text-muted-foreground"
                  data-testid={files.token ? 'bridge-token-hint' : 'bridge-token-missing'}
                >
                  {files.token ? t('admin.bridges.files.tokenHint') : t('admin.bridges.files.tokenMissing')}
                </p>
              </li>
            )}
            {isYarn && files.token && (
              <li className="space-y-1 py-2">
                <div className="flex items-center justify-between gap-3">
                  <span className="inline-flex items-center gap-2 font-mono text-xs text-foreground">
                    <KeyRoundIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
                    {S3_FILE}
                  </span>
                  {files.s3 && (
                    <Button
                      variant="outline"
                      size="sm"
                      onClick={() => saveBlob(s3Blob(files.s3!), S3_FILE)}
                      data-testid="bridge-download-s3"
                    >
                      <DownloadIcon />
                      {t('admin.bridges.files.download')}
                    </Button>
                  )}
                </div>
                <p
                  className="text-2xs text-muted-foreground"
                  data-testid={files.s3 ? 'bridge-s3-hint' : 'bridge-s3-missing'}
                >
                  {files.s3 ? t('admin.bridges.files.s3Hint') : t('admin.bridges.files.s3Missing')}
                </p>
              </li>
            )}
          </ul>
        </section>
      )}

      {isYarn && (
        <section className="space-y-2" data-testid="bridge-usage">
          <h2 className="text-sm font-medium text-foreground">{t('admin.bridges.files.usageTitle')}</h2>
          <p className="text-control text-muted-foreground">{t('admin.bridges.files.usage')}</p>
          <CodeBlock code={usageCommands(bucket)} className="text-2xs" />
          <p className="text-2xs text-muted-foreground">{t('admin.bridges.files.usageS3')}</p>
        </section>
      )}

      {files.xml.map((file) => (
        <CodeBlock
          key={file.name}
          label={file.name}
          code={file.content}
          maxHeight="max-h-64"
          className="text-2xs"
          data-testid={`bridge-file-${file.name}`}
        />
      ))}

      {files.others.length > 0 && (
        <DefinitionList testId="bridge-configuration">
          {files.others.map(([key, value]) => (
            <DefinitionRow key={key} label={key}>
              <span className="font-mono text-xs">{value}</span>
            </DefinitionRow>
          ))}
        </DefinitionList>
      )}
    </div>
  );
}
