// SPDX-License-Identifier: Apache-2.0
/**
 * Textes de l'écran « Kerberos » et de la carte « Kerberos » du membre (ADR 0114, lot KG2e, 2026-11-09), langue de
 * référence. Branché sous la clé `kerberos` de `fr.ts` ; `kerberos.en.ts` porte exactement les mêmes clés.
 */
export const kerberosFr = {
  title: 'Kerberos',
  subtitle:
    'Le KDC Kerberos géré de l’organisation : un KDC MIT isolé, déployé par graal sur votre infrastructure privée. Vos runs s’y authentifient, vos services s’y kerbérisent, et vos membres y obtiennent un ticket par leur SSO.',
  unavailable: {
    title: 'Kerberos géré non disponible',
    description:
      'Cette installation de graal n’a pas d’image de KDC géré, ou ses NetworkPolicies sont coupées. L’administrateur de la plateforme peut l’activer.',
  },
  codes: {
    KERBEROS_KDC_NOT_FOUND: 'L’organisation n’a pas de KDC géré.',
    KERBEROS_KDC_INVALID: 'Demande refusée par le KDC géré (nom, realm ou principal non admis).',
    KERBEROS_KDC_ALREADY_EXISTS: 'L’organisation a déjà un KDC géré.',
    KERBEROS_KDC_NOT_READY:
      'Le KDC ne sert pas encore ce principal : son redémarrage progressif est en cours.',
    KERBEROS_PRINCIPAL_NOT_FOUND: 'Ce principal n’existe plus.',
    KERBEROS_SSO_USERS_DISABLED: 'Les tickets des membres par SSO sont fermés sur ce KDC.',
    KERBEROS_USER_NAME_INVALID:
      'Aucun principal ne peut être tiré de ce nom d’utilisateur (minuscules, chiffres, « . », « _ », « - »).',
    KERBEROS_USER_NAME_TAKEN: 'Ce principal appartient déjà à un autre membre.',
    KERBEROS_USER_REVOKED: 'Ce membre a été révoqué par un administrateur : il ne reçoit plus de certificat.',
    KERBEROS_USER_LIMIT: 'Le KDC sert déjà 500 membres, le plafond de ce lot.',
    feature_disabled: 'Le KDC géré n’est pas disponible sur cette installation.',
  },
  create: {
    title: 'Aucun KDC géré',
    description:
      'Créez le KDC de l’organisation : graal le déploie dans le namespace d’une infrastructure privée et fiable, tire sa clé racine et la scelle dans votre coffre. Elle n’est jamais affichée.',
    infrastructure: 'Infrastructure',
    infrastructureHelp:
      'Seules les infrastructures Kubernetes fiables, privées à votre organisation et à namespace propre (hors de celui des runs) accueillent un KDC.',
    noInfrastructure: 'Aucune infrastructure ne peut accueillir le KDC.',
    realm: 'Realm',
    realmHelp: 'Majuscules, chiffres, « . » et « - ». Vide : {{realm}}.',
    realmInvalid: 'Un realm en majuscules : lettres, chiffres, « . » et « - », 63 caractères au plus.',
    submit: 'Créer le KDC',
    done: 'KDC {{realm}} créé : il démarre.',
    workloadUnsupported:
      'Cette infrastructure ne peut pas accueillir le KDC : elle doit être fiable, privée à votre organisation et avoir son propre namespace, hors de celui des runs.',
    workloadUnsupportedField: 'Infrastructure refusée par le serveur pour le KDC.',
  },
  summary: {
    title: 'KDC de l’organisation',
    realm: 'Realm',
    state: 'État',
    infrastructure: 'Infrastructure',
    address: 'Adresse (dans le cluster)',
    help: 'État lu dans le cluster. Joignable par les runs de l’organisation, les pods marqués clients du KDC et graal ; il ne sort vers rien. Toute modification passe par un redémarrage progressif, sans coupure.',
  },
  states: {
    running: 'Prêt',
    starting: 'Démarrage',
    stopped: 'Arrêté',
    failed: 'En échec',
    unknown: 'Inconnu',
  },
  remove: {
    action: 'Supprimer le KDC',
    title: 'Supprimer le KDC {{realm}} ?',
    confirm:
      'Ses objets quittent le cluster, ses principaux et sa clé racine scellée sont supprimés : les keytabs déjà émises cessent de valoir, et vos runs kerbérisés échouent. Les noms des membres restent figés à leur compte.',
    done: 'KDC supprimé.',
  },
  sso: {
    label: 'Tickets des membres par SSO',
    help: 'Ouvert : chaque membre obtient un ticket de ce KDC depuis son poste par la CLI graal (« graal kinit »), sans mot de passe Kerberos — certificat PKINIT de 5 minutes signé par graal, ticket de 8 heures au plus.',
    enabled: 'Tickets par SSO ouverts : le KDC redémarre progressivement.',
    disabled: 'Tickets par SSO fermés : plus aucun certificat n’est émis.',
    onNote: 'Ouvert. Un ticket déjà émis vaut jusqu’à sa fin (8 heures au plus) même après une fermeture.',
    offNote:
      'Fermé : aucun certificat n’est émis, les principaux des membres sortent du KDC et y reviendront tels quels.',
    memberCard: 'La carte « Kerberos » de chaque membre est dans son profil.',
  },
  kinds: {
    user: 'Membre',
    service: 'Service',
    run: 'Run',
  },
  principals: {
    title: 'Principaux',
    help: 'Les membres (créés à leur premier « graal kinit »), les services que vous déclarez et les runs de vos projets, dans le realm {{realm}}.',
    columns: {
      principal: 'Principal',
      kind: 'Sorte',
      owner: 'Rattaché à',
      kvno: 'kvno',
    },
    search: 'Rechercher un principal',
    keytab: 'Keytab',
    keytabLabel: 'Télécharger la keytab de {{name}}',
    revokeLabel: 'Révoquer {{name}}',
    restoreLabel: 'Rétablir {{name}}',
    rotate: 'Nouvelle clé',
    rotateLabel: 'Nouvelle clé pour {{name}}',
    removeLabel: 'Retirer {{name}}',
    remove: 'Retirer',
    revoke: 'Révoquer',
    restore: 'Rétablir',
    revokedBadge: 'Révoqué',
    removed: '{{name}} retiré.',
    restored:
      '{{name}} rétabli : le KDC redémarre progressivement, le membre reçoit de nouveau un certificat.',
    revoked: '{{name}} révoqué : il ne reçoit plus de certificat.',
    rotated: '{{name}} : nouvelle clé (kvno {{kvno}}). Téléchargez la nouvelle keytab.',
    removeTitle: 'Retirer {{name}} ?',
    removeConfirm:
      'Ses keytabs cessent de valoir dès que le KDC a redémarré. Le service qui s’en sert ne s’authentifie plus.',
    revokeTitle: 'Révoquer {{name}} ?',
    revokeConfirm:
      'Le membre sort du KDC et ne reçoit plus de certificat ; son nom reste le sien, jamais donné à un autre. Un ticket déjà émis vaut jusqu’à sa fin (8 heures au plus).',
    revokedNote:
      'Un membre révoqué reste listé, marqué « Révoqué » : « Rétablir » le remet dans le KDC sous le même nom (500 membres au plus). Un membre supprimé du fournisseur d’identité est révoqué chaque jour par graal.',
    subject: 'Identifiant SSO (sub) du membre',
    declared: 'Déclaré par un administrateur',
    empty: {
      title: 'Aucun principal',
      description: 'Déclarez un service ci-dessous ; les runs et les membres arrivent d’eux-mêmes.',
    },
  },
  service: {
    title: 'Déclarer un principal de service',
    help: 'Pour kerbériser un de vos services contre ce KDC (métastore Hive, NameNode, HTTP en SPNEGO) : sa keytab se télécharge ensuite, dans le realm {{realm}}.',
    name: 'Nom',
    nameHelp: '<service>/<hôte>, sans realm. « HTTP » est le seul service en majuscules.',
    problems: {
      format:
        'La forme <service>/<hôte> : service en minuscules (ou HTTP), hôte en minuscules, chiffres, « . » et « - ».',
      reserved: 'Nom réservé : krbtgt, kadmin, kiprop, K/M et run/ ne se déclarent pas.',
    },
    refusedField: 'Nom refusé par le serveur.',
    created: '{{name}} déclaré : le KDC redémarre progressivement.',
    submit: 'Déclarer',
  },
  card: {
    title: 'Votre ticket Kerberos',
    realm: 'Realm',
    principal: 'Votre principal',
    kdc: 'KDC',
    reachCluster:
      'Le KDC n’est joignable que depuis le cluster de l’organisation : le relais HTTPS qui l’ouvrira aux postes est à venir. Hors du cluster, « graal kinit » échoue et dit pourquoi.',
    reachProxy:
      'Le KDC est joint par le relais HTTPS de graal : un poste hors du cluster obtient son ticket.',
    principalHelp:
      'Tiré de votre nom d’utilisateur et figé à votre compte à votre premier « graal kinit » : un changement de nom ne le change plus.',
    commandsTitle: 'Depuis votre poste',
    commandsHelp:
      'Il faut la CLI graal (Node 24 ou plus) et MIT Kerberos avec PKINIT (paquets krb5-pkinit et krb5-k5tls sous Debian et Ubuntu, le second pour le relais HTTPS). La connexion se fait par votre SSO, le ticket vaut 8 heures au plus ; la clé privée naît et reste sur le poste.',
    commandsLabel: 'Commandes',
    caTitle: 'Autorité PKINIT',
    caHelp:
      'L’ancre publique de votre realm : « graal kinit » la range lui-même, la télécharger ne sert qu’aux outils du poste qui en ont besoin.',
    krb5Title: 'krb5.conf',
    krb5Help:
      'Rendu par graal : AES seul, TCP seul, sans DNS. Remplacez {{marker}} par le chemin absolu de l’autorité ; « graal kinit » le fait pour vous.',
    download: 'Télécharger {{file}}',
    states: {
      noKdc: {
        title: 'Pas de KDC Kerberos',
        description: 'Votre organisation n’a pas de KDC géré : son administrateur peut en créer un.',
      },
      ssoOff: {
        title: 'Tickets par SSO fermés',
        description:
          'Votre organisation a un KDC géré, mais n’y a pas ouvert les tickets des membres par SSO. Son administrateur peut les ouvrir.',
      },
      notHuman: {
        title: 'Réservé aux membres de l’organisation',
        description:
          'Un ticket Kerberos par SSO est délivré à un membre de cette organisation connecté par son SSO, jamais à un administrateur de la plateforme ni à un jeton d’agent.',
      },
      nameInvalid: {
        title: 'Nom d’utilisateur inutilisable',
        description:
          'Aucun principal ne peut être tiré de votre nom d’utilisateur (minuscules, chiffres, « . », « _ », « - », sans espace). L’administrateur de l’organisation peut le corriger.',
      },
      unavailable: {
        title: 'Kerberos géré non disponible',
        description: 'Cette installation de graal n’a pas de KDC géré.',
      },
    },
  },
};
