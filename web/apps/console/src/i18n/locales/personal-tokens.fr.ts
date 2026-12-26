// SPDX-License-Identifier: Apache-2.0

/** Textes des jetons personnels (ADR 0138). Mêmes clés que `personal-tokens.en.ts`. */
export const personalTokensFr = {
  title: 'Mes jetons',
  description:
    'Un jeton personnel est un mot de passe réservé à la connexion SQL. Il n’ouvre ni la console ni l’API.',
  name: 'Nom',
  days: 'Durée (jours)',
  create: 'Créer un jeton',
  scopeHint: 'Portée : lake:query (interroger les entrepôts). Vos droits sont vérifiés à chaque usage.',
  created: 'Jeton « {{name}} » créé',
  shownOnce: 'Copiez-le maintenant : il ne sera plus jamais affiché, et quitter cette page le fait perdre.',
  done: 'J’ai copié le jeton',
  empty: 'Aucun jeton.',
  endsWith: 'se termine par {{last4}}',
  id: 'identifiant {{id}}',
  dates: 'Créé le {{created}} · expire le {{expires}} · dernier usage : {{used}}',
  never: 'jamais',
  states: { active: 'Actif', expired: 'Expiré', revoked: 'Révoqué' },
  revoke: 'Révoquer',
  revoked: 'Jeton « {{name}} » révoqué',
  confirmTitle: 'Révoquer le jeton',
  confirm:
    'Révoquer « {{name}} » ? Les programmes qui l’utilisent seront refusés. Cette action est définitive.',
  ofUserTitle: 'Jetons personnels',
  ofUserDescription: 'Noms et dates des jetons de cette personne. Leur valeur n’est conservée nulle part.',
  longest_one: 'Un jeton dure {{count}} jour au plus.',
  longest_other: 'Un jeton dure {{count}} jours au plus.',
  errors: {
    lifetime_one: 'Durée refusée : {{count}} jour au plus.',
    lifetime_other: 'Durée refusée : {{count}} jours au plus.',
    limit: 'Nombre maximal de jetons actifs atteint : révoquez-en un d’abord.',
    invalid: 'Nom ou durée refusés. La durée maximale est fixée par l’installation.',
    browserOnly: 'Les jetons ne se gèrent que depuis votre propre session, dans votre organisation.',
    forbidden: 'Vous n’avez pas le droit de faire cela.',
    stale: 'La liste n’a pas pu être relue, elle est peut-être dépassée : {{detail}}',
    failed: 'L’opération a échoué : {{detail}}',
  },
};
