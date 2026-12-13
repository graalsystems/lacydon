// SPDX-License-Identifier: Apache-2.0
/**
 * Connexions liées à un job (ADR 0109, 2026-11-05) : le champ de l'assistant et de l'onglet Définition,
 * leur lecture au Résumé, « Utilisée par » d'une connexion et les pastilles d’entrées et sorties des cartes du graphe d’un workflow.
 */
export const connectionBindingsFr = {
  field: 'Connexions liées',
  help: 'Chaque run reçoit les éléments de la connexion en variables, sous le préfixe choisi : <PRÉFIXE>_HOST, <PRÉFIXE>_PASSWORD… Un préfixe qui contient « __ » donne <PRÉFIXE>__CREDENTIALS, le DSN que lit dlt. Les valeurs secrètes passent par le Secret du run, si l’identité du job peut lire le secret de la connexion. Pour un magasin Ecphoria, le rôle est le mode d’accès : Source reçoit la clé en lecture seule (droit /datastore/read), Destination la clé d’écriture (droit /datastore/edit) ; la clé d’administration ne se lie jamais.',
  continuousHelp:
    'Un job continu ne reçoit pas ses connexions liées : son lancement est refusé tant qu’il en porte.',
  columns: {
    connection: 'Connexion',
    role: 'Rôle',
    prefix: 'Préfixe',
  },
  prefixPlaceholder: 'SOURCE_PG',
  roles: {
    source: 'Source',
    destination: 'Destination',
  },
  problems: {
    tooMany: 'Au plus 16 connexions liées par job.',
    connectionRequired: 'Liaison {{row}} : choisir une connexion.',
    roleInvalid: 'Liaison {{row}} : choisir un rôle, source ou destination.',
    prefixInvalid:
      'Liaison {{row}} : préfixe en majuscules, chiffres et « _ », commençant par une lettre, 48 caractères au plus.',
    prefixReserved:
      'Liaison {{row}} : le préfixe {{detail}} est réservé à la plateforme (GRAAL, AWS, SPARK, PYTHON…).',
    prefixDuplicate: 'Liaison {{row}} : le préfixe {{detail}} est déjà pris dans ce job.',
    prefixOverlap:
      'Liaison {{row}} : ce préfixe et {{detail}} se prolongent l’un l’autre, leurs variables se confondraient.',
    connectionUnknown: 'Liaison {{row}} : cette connexion n’est pas une connexion du projet.',
    connectionUnsupported:
      'Liaison {{row}} : une connexion {{detail}} ne se lie pas (bases, http, s3 et magasin Ecphoria seulement).',
    connectionIncomplete:
      'Liaison {{row}} : la connexion n’a pas de destination (hôte, URL de base, bucket ou magasin).',
    envCollision:
      'Liaison {{row}} : la variable {{detail}} est déjà posée par les variables d’environnement du job.',
  },
  summary: {
    none: 'Aucune',
    variables: 'Variables du run',
    variablesOf: 'Variables de la liaison {{prefix}}',
    secret: 'Secret du run',
    file: 'fichier monté',
    unknownType: 'Type de la connexion inconnu : les noms se lisent une fois la connexion visible.',
  },
  usedBy: {
    title: 'Utilisée par',
    description:
      'Les jobs du projet qui lient cette connexion : chaque run reçoit ses éléments en variables, sous le préfixe du job.',
    empty: 'Aucun job du projet ne lie cette connexion.',
    partial: 'Seuls les {{count}} premiers jobs du projet sont examinés.',
    columns: {
      job: 'Job',
      role: 'Rôle',
      prefix: 'Préfixe',
    },
  },
  graph: {
    sources: 'Entrées lues',
    destinations: 'Sorties écrites',
    pill: '{{name}}, {{role}}, préfixe {{prefix}} : ouvrir la connexion',
    tooltipType: 'Type : {{type}}',
    tooltipRole: 'Rôle : {{role}}',
    tooltipPrefix: 'Variables du run : {{variables}}',
    more: '+{{count}}',
    moreHint_one: '{{count}} autre connexion : {{names}}',
    moreHint_other: '{{count}} autres connexions : {{names}}',
    data: 'Données ({{count}})',
    dataHint:
      'Les connexions que les étapes lisent et écrivent. Cliquer sur une connexion met en évidence les étapes qui l’utilisent.',
    dataList: 'Connexions du workflow',
    reads_one: 'lue par {{count}} étape',
    reads_other: 'lue par {{count}} étapes',
    writes_one: 'écrite par {{count}} étape',
    writes_other: 'écrite par {{count}} étapes',
    highlight: 'Mettre en évidence les étapes qui utilisent {{name}}',
    open: 'Ouvrir la connexion {{name}}',
  },
} as const;
