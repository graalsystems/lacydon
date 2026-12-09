// SPDX-License-Identifier: Apache-2.0
/**
 * Textes du provisionnement SCIM d'un locataire (ADR 0121, §6 console), langue de référence. Branché sous la clé
 * `access.scim` de `fr.ts` ; `scim.en.ts` porte exactement les mêmes clés.
 */
export const scimFr = {
  title: 'Provisionnement SCIM',
  description:
    'Microsoft Entra ID (ou tout client SCIM 2.0) crée, met à jour, désactive et supprime les comptes et les groupes de l’organisation, avant même leur première connexion.',
  badge: 'SCIM',
  badgeHint: 'Provisionné par l’annuaire de l’organisation (SCIM).',
  states: { armed: 'Armé', disarmed: 'Non armé' },
  facts: {
    url: 'URL du locataire',
    token: 'Jeton secret',
    tokenNone: 'Aucun jeton : l’annuaire est refusé.',
    tokenMasked: 'se termine par {{last4}}',
    rotated: 'créé {{when}}',
    lastUsed: 'Dernier usage',
    neverUsed: 'Jamais',
  },
  token: {
    create: 'Créer le jeton',
    rotate: 'Faire tourner le jeton',
    created: 'Jeton SCIM créé : SCIM est armé.',
    rotated: 'Nouveau jeton SCIM : l’ancien est refusé dès maintenant.',
    revealTitle: 'Le jeton SCIM de l’organisation',
    once: 'Copiez-le maintenant dans le champ « Jeton secret » d’Entra : il ne sera plus jamais affiché. Perdu, faites tourner le jeton.',
    done: 'J’ai copié le jeton',
    rotateTitle: 'Faire tourner le jeton SCIM ?',
    rotateConfirm:
      'L’ancien jeton cesse AUSSITÔT d’être accepté : le provisionnement d’Entra échouera jusqu’à ce que vous y colliez le nouveau.',
  },
  disarm: {
    action: 'Désarmer',
    title: 'Désarmer le provisionnement SCIM ?',
    confirm:
      'Plus aucun jeton n’est accepté et l’IdP de liaison est oublié. Les comptes et les groupes déjà provisionnés restent dans l’organisation.',
    done: 'Provisionnement SCIM désarmé.',
  },
  link: {
    label: 'IdP de liaison',
    none: 'Aucun',
    help: 'Chaque compte provisionné est lié à son identité chez ce fournisseur (l’externalId SCIM) : sa première connexion ouvre CE compte. Les annuaires LDAP et Active Directory ne se lient pas.',
    noneWarning:
      'Sans IdP de liaison, un compte provisionné n’a pas de mot de passe et ne s’ouvre par aucune connexion fédérée.',
    saved: 'IdP de liaison enregistré.',
  },
  entra: {
    title: 'Brancher Microsoft Entra ID',
    steps: {
      app: 'Centre d’administration Entra › Applications d’entreprise › Nouvelle application › « Créer votre propre application » (application hors galerie).',
      provisioning: 'Approvisionnement › mode d’approvisionnement « Automatique ».',
      credentials:
        'Informations d’identification de l’administrateur : « URL du locataire » = l’URL ci-dessus, « Jeton secret » = le jeton SCIM ; puis « Tester la connexion ».',
      mapping:
        'Mappages › utilisateurs : faites correspondre objectId → externalId. C’est l’identité que Microsoft rend à la connexion : sans ce mappage, la première connexion n’ouvre pas le compte provisionné.',
      scope:
        'Paramètres › Étendue : « Synchroniser uniquement les utilisateurs et les groupes affectés » ; affectez-les à l’application, puis démarrez l’approvisionnement.',
    },
  },
  disabled: {
    title: 'Provisionnement SCIM désactivé',
    description: 'Le provisionnement SCIM est désactivé sur cette installation de graal.',
  },
  forbidden: 'Le provisionnement SCIM se règle par l’administrateur de l’organisation.',
  errors: {
    forbidden: 'Geste refusé : il est réservé à l’administrateur de l’organisation.',
    identityProviderInvalid:
      'Ce fournisseur ne peut pas servir de liaison : il est inconnu, ou c’est un annuaire LDAP / Active Directory.',
    failed: 'Le geste a échoué : {{detail}}',
  },
  group: {
    readOnly:
      'Groupe géré par l’annuaire (SCIM) : son nom, ses membres et sa suppression se décident dans Microsoft Entra ID. Il reçoit des rôles ici comme tout groupe.',
    managed:
      'Ce groupe est géré par l’annuaire (SCIM) : renommez-le, changez ses membres ou supprimez-le dans Microsoft Entra ID.',
  },
  member: {
    externalId: 'Identifiant dans l’annuaire',
    note: 'Compte provisionné par l’annuaire (SCIM) : sa désactivation et sa suppression viennent de Microsoft Entra ID.',
  },
};
