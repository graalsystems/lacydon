// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { ArrowDownToLineIcon, ArrowUpFromLineIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { connectionsQuery } from '@/features/data/connections/connection-api';
import { EntityRef } from '@/features/references/entity-ref';
import { cn } from '@/lib/utils';
import { bindingsOf, bindingVariables, isOAuthAuthType, type BindingRole } from './connection-bindings';

/**
 * Le rôle d'une liaison (ADR 0109) : jamais un statut, donc jamais une couleur de statut — un libellé et
 * une flèche (entrée : la source, sortie : la destination). Partagé par le Résumé d'un job, « Utilisée
 * par » d'une connexion et les nœuds de connexion du graphe d'un workflow.
 */
export function BindingRoleBadge({ role, className }: { role: BindingRole; className?: string }) {
  const { t } = useTranslation();
  const Icon = role === 'source' ? ArrowDownToLineIcon : ArrowUpFromLineIcon;
  return (
    <Badge
      variant={role === 'source' ? 'secondary' : 'outline'}
      className={cn('gap-1', className)}
      data-role={role}
    >
      <Icon className="size-3" aria-hidden />
      {t(`connectionBindings.roles.${role}`)}
    </Badge>
  );
}

/**
 * Onglet Résumé — les connexions LIÉES du job : la connexion par son NOM et un lien (règle 21), son rôle,
 * son préfixe, et les variables que chaque run reçoit (`bindingVariables`, mêmes noms que graal-api ;
 * les secrètes viennent du Secret du run, jamais en clair). Une seule requête : la liste des connexions
 * du projet, celle des références.
 */
export function JobBindingsSummary({
  tenantId,
  projectId,
  options,
}: {
  tenantId: string;
  projectId: string;
  options: Record<string, unknown>;
}) {
  const { t } = useTranslation();
  const bindings = bindingsOf(options);
  const connections = useQuery({ ...connectionsQuery(tenantId, projectId), enabled: bindings.length > 0 });
  if (bindings.length === 0) return null;
  return (
    <section className="space-y-2" aria-labelledby="job-bindings-title" data-testid="job-bindings">
      <h4 id="job-bindings-title" className="text-caption text-muted-foreground uppercase">
        {t('connectionBindings.field')}
      </h4>
      <ul className="divide-y rounded-xl border">
        {bindings.map((binding, index) => {
          const connection = connections.data?.find((item) => item.id === binding.connection_id);
          const type = connection?.type;
          const variables = bindingVariables(type, binding.prefix, connection?.auth_type);
          return (
            <li
              key={`${binding.prefix}-${index}`}
              className="space-y-1.5 px-3 py-2"
              data-testid={`job-binding-${binding.prefix}`}
            >
              <div className="flex flex-wrap items-center gap-2 text-control">
                <WorkloadIcon kind="connection" type={type} className="size-3.5 text-muted-foreground" />
                <EntityRef
                  tenantId={tenantId}
                  kind="connection"
                  id={binding.connection_id}
                  scope={{ projectId }}
                  className="font-mono text-xs"
                />
                <BindingRoleBadge role={binding.role} />
                <span className="font-mono text-xs text-foreground">{binding.prefix}</span>
                {isOAuthAuthType(connection?.auth_type) && (
                  <span
                    className="text-2xs text-muted-foreground"
                    data-testid={`job-binding-auth-${binding.prefix}`}
                  >
                    {t(`connections.authTypes.${connection?.auth_type ?? 'none'}`)}
                  </span>
                )}
              </div>
              {variables.length > 0 ? (
                <p
                  className="flex flex-wrap gap-x-3 gap-y-0.5 text-2xs text-muted-foreground"
                  aria-label={t('connectionBindings.summary.variablesOf', { prefix: binding.prefix })}
                >
                  {variables.map((variable) => (
                    <span key={variable.name} className="font-mono">
                      {variable.name}
                      {variable.kind !== 'plain' && (
                        <span className="font-sans">
                          {' · '}
                          {t(`connectionBindings.summary.${variable.kind}`)}
                        </span>
                      )}
                    </span>
                  ))}
                </p>
              ) : (
                <p className="text-2xs text-muted-foreground">
                  {t('connectionBindings.summary.unknownType')}
                </p>
              )}
            </li>
          );
        })}
      </ul>
    </section>
  );
}
