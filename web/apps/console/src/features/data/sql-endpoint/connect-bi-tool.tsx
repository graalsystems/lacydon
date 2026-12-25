// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions, useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { PlugIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from '@/components/ui/dialog';

/** `describeSqlEndpoint` (ADR 0139). */
export type SqlEndpointDescription = {
  host: string;
  port: number;
  catalog: string;
  user_name: string;
  restart_required?: boolean;
};

/**
 * 501 when the installation does not serve the endpoint, 404 when the person may use no data warehouse: in both cases
 * there is nothing to show, and nothing to ask again.
 */
export const sqlEndpointQuery = (tenantId: string) =>
  queryOptions({
    queryKey: [tenantId, 'sql-endpoint'] as const,
    queryFn: ({ signal }) =>
      apiFetch<SqlEndpointDescription>({ url: '/me/sql-endpoint', method: 'GET', signal }),
    retry: false,
    staleTime: 60_000,
  });

export const jdbcUrl = (endpoint: SqlEndpointDescription) =>
  `jdbc:trino://${endpoint.host}:${endpoint.port}/${endpoint.catalog}?SSL=true`;

export const pythonSnippet = (endpoint: SqlEndpointDescription) =>
  [
    '# pip install trino',
    'import os',
    'import trino',
    '',
    'connection = trino.dbapi.connect(',
    `    host="${endpoint.host}", port=${endpoint.port}, http_scheme="https", catalog="${endpoint.catalog}",`,
    `    auth=trino.auth.BasicAuthentication("${endpoint.user_name}", os.environ["GRAAL_TOKEN"]),`,
    ')',
  ].join('\n');

/** The "Connect a BI tool" button of the Data page, shown only where the SQL endpoint answers. */
export function ConnectBiTool({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const endpoint = useQuery(sqlEndpointQuery(tenantId)).data;
  if (!endpoint?.host) return null;

  const fields = [
    ['host', endpoint.host],
    ['port', String(endpoint.port)],
    ['catalog', endpoint.catalog],
    ['user', endpoint.user_name],
  ] as const;

  return (
    <Dialog>
      <DialogTrigger asChild>
        <Button variant="outline" size="sm" data-testid="connect-bi-tool">
          <PlugIcon aria-hidden />
          {t('sqlEndpoint.button')}
        </Button>
      </DialogTrigger>
      <DialogContent
        className="max-h-[85vh] overflow-y-auto sm:max-w-2xl"
        data-testid="connect-bi-tool-dialog"
      >
        <DialogHeader>
          <DialogTitle>{t('sqlEndpoint.title')}</DialogTitle>
          <DialogDescription>{t('sqlEndpoint.description')}</DialogDescription>
        </DialogHeader>
        <div className="space-y-4 text-sm">
          {endpoint.restart_required && (
            <p role="alert" className="text-destructive">
              {t('sqlEndpoint.restartRequired')}
            </p>
          )}
          <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1">
            {fields.map(([name, value]) => (
              <div key={name} className="contents">
                <dt className="text-muted-foreground">{t(`sqlEndpoint.fields.${name}`)}</dt>
                <dd className="font-mono text-xs break-all">{value}</dd>
              </div>
            ))}
            <div className="contents">
              <dt className="text-muted-foreground">{t('sqlEndpoint.fields.password')}</dt>
              <dd>
                {t('sqlEndpoint.password')}{' '}
                <Link to="/$tenant/preferences" params={{ tenant: tenantId }} className="underline">
                  {t('sqlEndpoint.tokensLink')}
                </Link>
              </dd>
            </div>
          </dl>
          <CodeBlock code={jdbcUrl(endpoint)} label={t('sqlEndpoint.jdbcUrl')} wrap />
          <ul className="list-disc space-y-1 pl-5">
            <li>{t('sqlEndpoint.tools.dbeaver')}</li>
            <li>{t('sqlEndpoint.tools.powerBi')}</li>
            <li>{t('sqlEndpoint.tools.tableau')}</li>
          </ul>
          <CodeBlock code={pythonSnippet(endpoint)} label="Python" />
          <p className="text-muted-foreground">{t('sqlEndpoint.readOnly')}</p>
        </div>
      </DialogContent>
    </Dialog>
  );
}
