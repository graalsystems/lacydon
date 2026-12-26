// SPDX-License-Identifier: Apache-2.0
/**
 * Texts of Kerberos realms and identities (ADR 0114, lot K2, PR 4 of the K2/K3 plan, 2026-11-25), reference
 * language: "Realms" tab of `/$tenant/kerberos`, identities of a project
 * (`/$tenant/projects/$projectId/kerberos-identities`), "Identité Kerberos" selector of a connection and its
 * conversion. Plugged in under the `kerberosK2` key of `fr.ts`; `kerberos-k2.en.ts` carries exactly the same keys.
 */
export const kerberosK2Fr = {
  tabs: { kdc: 'KDC géré', realms: 'Realms' },
  /** The contract's EXPLICIT 501 `feature_disabled` responses (`reason`): states, never failures. */
  reasons: {
    realms: {
      title: 'Realms Kerberos non servis',
      description:
        'Cette installation de graal ne sert pas encore les realms Kerberos (fonction « kerberos.realms »). Ils arrivent avec la mise à jour du lot K2.',
    },
    identities: {
      title: 'Identités Kerberos non servies',
      description:
        'Cette installation de graal ne sert pas encore les identités Kerberos (fonction « kerberos.identities »). Elles arrivent avec la mise à jour du lot K2.',
    },
    clusterSecret: {
      title: 'Secret du cluster indisponible',
      description:
        'Cette installation ne peut pas vérifier où vit le Secret d’une identité « Secret du cluster » (fonction « kerberos.identity.cluster-secret »). Rien n’a été créé.',
    },
    kdc: {
      title: 'KDC géré non disponible',
      description:
        'Le KDC géré de l’organisation n’a pas d’image sur cette installation, ou ses NetworkPolicies sont coupées : une identité « KDC géré » ne peut pas être servie.',
    },
    unknown: {
      title: 'Fonction indisponible',
      description: 'Cette fonction Kerberos n’est pas disponible sur cette installation.',
    },
  },
  codes: {
    KERBEROS_REALM_NOT_FOUND: 'Ce realm n’existe plus dans l’organisation.',
    KERBEROS_REALM_ALREADY_EXISTS:
      'L’organisation déclare déjà un realm de ce nom, ou c’est le realm de son KDC géré.',
    KERBEROS_REALM_INVALID:
      'Realm refusé : nom, KDC, chiffrements, domain_realm, capaths ou durées non admis (le realm du KDC géré ne se modifie pas d’ici).',
    KERBEROS_REALM_IN_USE:
      'Une identité Kerberos désigne encore ce realm : supprimez-la ou changez son realm d’abord.',
    KERBEROS_IDENTITY_NOT_FOUND: 'Cette identité n’existe plus dans le projet.',
    KERBEROS_IDENTITY_ALREADY_EXISTS: 'Le projet a déjà une identité de ce nom.',
    KERBEROS_IDENTITY_INVALID:
      'Identité refusée : un champ manque pour cette source, le secret n’est pas lié au projet ou n’a pas son label, la keytab n’a pas de clé AES pour ce principal, ou l’organisation n’a pas de KDC géré.',
    KERBEROS_IDENTITY_IN_USE:
      'Une connexion désigne encore cette identité : changez son mode Kerberos d’abord.',
  },
  forbidden:
    'Vous n’avez pas le droit de faire ce geste (administrateur de l’organisation ou du projet requis).',
  realms: {
    title: 'Realms Kerberos',
    help: 'Les realms des KDC que vos runs joignent (Active Directory, MIT, FreeIPA) : leurs KDC, chiffrements, domaines et chemins de confiance. Un nom de realm n’est unique que dans l’organisation.',
    new: 'Déclarer un realm',
    search: 'Rechercher un realm',
    empty: {
      title: 'Aucun realm déclaré',
      description:
        'Déclarez le realm de votre annuaire (AD.EXEMPLE.FR) pour que les identités Kerberos de vos projets s’y authentifient.',
    },
    columns: {
      name: 'Realm',
      kdcs: 'KDC',
      enctypes: 'Chiffrements',
      domainRealm: 'Domaines',
      lifetimes: 'Durées',
      origin: 'Origine',
    },
    managed: 'Géré',
    declared: 'Déclaré',
    managedNote: 'Projection du KDC géré, en lecture seule.',
    managedLink: 'Voir le KDC géré',
    managedLinkLabel: 'Voir le KDC géré du realm {{name}}',
    defaultEnctypes: 'AES (défaut)',
    defaultLifetime: 'défaut du KDC',
    lifetimeTicket: 'ticket {{value}}',
    lifetimeRenew: 'renouvelable {{value}}',
    edit: 'Modifier',
    editLabel: 'Modifier le realm {{name}}',
    remove: 'Supprimer',
    removeLabel: 'Supprimer le realm {{name}}',
    removeTitle: 'Supprimer le realm {{name}} ?',
    removeConfirm:
      'Les runs ne joindront plus ses KDC. Une identité qui le désigne encore bloque la suppression.',
    removed: 'Realm {{name}} supprimé',
    created: 'Realm {{name}} déclaré',
    saved: 'Realm {{name}} enregistré',
    form: {
      createTitle: 'Déclarer un realm Kerberos',
      editTitle: 'Modifier le realm {{name}}',
      description: 'AES seul ; durées en secondes, 300 au moins. Le nom ne change plus une fois déclaré.',
      name: 'Nom du realm',
      nameHelp: 'En majuscules (AD.EXEMPLE.FR). Jamais GRAAL, *.GRAAL ni le realm du KDC géré.',
      kdcs: 'KDC',
      kdcsHelp: 'De 1 à 5 « hôte » ou « hôte:port » (88 par défaut), joints en TCP seulement.',
      enctypesHelp:
        'Chiffrements que le run demande et accepte ; aucun coché : les deux AES SHA-1 par défaut.',
      enctypes: {
        'aes256-cts-hmac-sha1-96': 'aes256-cts-hmac-sha1-96',
        'aes128-cts-hmac-sha1-96': 'aes128-cts-hmac-sha1-96',
        'aes256-cts-hmac-sha384-192': 'aes256-cts-hmac-sha384-192',
        'aes128-cts-hmac-sha256-128': 'aes128-cts-hmac-sha256-128',
      },
      domainRealm: 'Domaines des services',
      domainRealmHelp:
        'Hôtes (namenode.ad.exemple.fr) et suffixes DNS (.ad.exemple.fr) dont les services sont dans ce realm ([domain_realm]).',
      capaths: 'Chemins de confiance',
      capathsHelp:
        'Pour chaque realm cible, le realm intermédiaire, ou « . » pour une confiance directe ([capaths]).',
      capathsTarget: 'Realm cible',
      capathsVia: 'Par',
      ticketLifetime: 'Durée d’un ticket (s)',
      renewLifetime: 'Durée renouvelable (s)',
      lifetimeHelp: 'En secondes, 300 au moins ; vide : celle du KDC.',
      descriptionField: 'Description',
      submit: 'Déclarer',
      problems: {
        nameFormat: 'Lettres majuscules, chiffres, « . », « _ » et « - », sans point au début ni à la fin.',
        nameReserved: 'Nom réservé : GRAAL et *.GRAAL appartiennent à la plateforme.',
        nameManaged: 'C’est le realm du KDC géré : il est déjà là, en lecture seule.',
        nameTaken: 'Un realm de ce nom est déjà déclaré.',
        kdcsMax: 'Cinq KDC au plus.',
        kdc: '« {{value}} » n’est pas un hôte ou un hôte:port.',
        domain: '« {{value}} » n’est ni un hôte ni un suffixe DNS (.exemple.fr).',
        capathTarget: 'Ligne {{row}} : le realm cible est en majuscules (AD.EXEMPLE.FR).',
        capathVia: 'Ligne {{row}} : un realm en majuscules, ou « . ».',
        capathDuplicate: 'Ligne {{row}} : ce realm cible est déjà listé.',
        lifetime: 'Un nombre entier de secondes, 300 au moins.',
      },
    },
  },
  identities: {
    title: 'Identités Kerberos',
    subtitle: 'Les principaux sous lesquels les runs de {{project}} s’authentifient, et d’où vient leur clé.',
    subtitle_unnamed:
      'Les principaux sous lesquels les runs de ce projet s’authentifient, et d’où vient leur clé.',
    new: 'Nouvelle identité',
    newTitle: 'Nouvelle identité Kerberos',
    newSubtitle:
      'Un principal, son realm et la source de sa clé. Aucune valeur secrète ne passe ici : une keytab ou un mot de passe reste dans un secret de la plateforme.',
    search: 'Rechercher une identité',
    empty: {
      title: 'Aucune identité Kerberos',
      description:
        'Une connexion HDFS, métastore Hive ou Kafka kerbérisée désigne l’identité sous laquelle ses runs s’authentifient.',
    },
    columns: {
      name: 'Nom',
      principal: 'Principal',
      realm: 'Realm',
      source: 'Source',
      kvno: 'kvno',
      expires: 'Expiration',
    },
    sources: {
      keytab: 'Keytab',
      password: 'Mot de passe',
      clusterSecret: 'Secret du cluster',
      managed: 'KDC géré',
    },
    sourceHelp: {
      keytab:
        'Une keytab en base64 dans un secret de la plateforme, lue par graal à l’écriture (kvno, chiffrements).',
      password:
        'Le mot de passe d’un compte de service, dans un secret de la plateforme. Un mauvais mot de passe fait échouer le run sans réessai, pour ne pas verrouiller le compte.',
      clusterSecret:
        'La keytab, ou des jetons de délégation HDFS, restent dans un Secret de votre cluster que graal ne lit jamais ; les runs s’exécutent sur cette infrastructure seulement.',
      managed: 'Le principal du projet dans le KDC géré de l’organisation : graal tient sa clé.',
    },
    sourceLabel: 'Source de la clé',
    expiry: {
      expired: 'Expirée',
      soon: 'Expire bientôt',
      none: 'Non déclarée',
    },
    managedRealm: 'Realm du KDC géré',
    form: {
      name: 'Nom',
      nameHelp: 'Unique dans le projet : minuscules, chiffres, « - » et « _ ».',
      principal: 'Principal',
      principalHelp: 'nom[/instance]@REALM, tel que l’annuaire le connaît (svc-graal@AD.EXEMPLE.FR).',
      realm: 'Realm',
      realmHelp: 'Un realm déclaré de l’organisation (onglet « Realms » de Kerberos).',
      noRealm: 'Aucun realm déclaré : un administrateur de l’organisation le déclare dans Kerberos → Realms.',
      keytabSecret: 'Secret de la keytab',
      keytabSecretHelp:
        'Un secret du projet étiqueté graal.systems/kerberos-keytab=true (et graal.systems/kerberos-realm=<REALM>).',
      passwordSecret: 'Secret du mot de passe',
      passwordSecretHelp:
        'Un secret du projet étiqueté graal.systems/kerberos-password=true (et graal.systems/kerberos-realm=<REALM>).',
      noSecret: 'Aucun secret du projet ne porte le label {{label}} : créez-le dans Secrets.',
      infrastructure: 'Infrastructure',
      infrastructureHelp:
        'Le namespace de cette infrastructure porte le Secret ; les runs de l’identité y tournent, et là seulement. Il faut le droit de la modifier (/infrastructure/edit).',
      infrastructureOption: '{{name}} — namespace {{namespace}}',
      infrastructureOptionUntrusted: '{{name}} — namespace {{namespace}} (non fiable)',
      infrastructureOptionNamed: '{{name}}',
      infrastructureOptionNamedUntrusted: '{{name}} (non fiable)',
      noInfrastructure:
        'Aucune infrastructure Kubernetes privée à namespace propre : un administrateur l’enregistre dans Ressources → Infrastructures.',
      infrastructureRefused: 'Non proposées : {{list}}.',
      infrastructureRefusedItem: '{{name}} ({{reason}})',
      infrastructureRefusals: {
        notKubernetes: 'pas un cluster Kubernetes',
        shared: 'partagée entre organisations',
        noNamespace: 'sans namespace propre',
      },
      secretName: 'Nom du Secret',
      secretNameHelp:
        'Le Secret Kubernetes du namespace, posé par vous (kubectl create secret). Jamais un nom que graal crée (…-run-credentials, …-pull, kdc-…).',
      secretKey: 'Clé du Secret',
      secretKeyHelp: 'La clé du Secret qui porte la keytab, ou le fichier de jetons de hdfs fetchdt.',
      content: 'Contenu',
      contents: { keytab: 'Keytab', 'delegation-token': 'Jetons de délégation (HDFS seul)' },
      kvno: 'kvno déclaré',
      kvnoHelp:
        'Facultatif, déclaré : la version de la clé que porte le Secret. graal ne lit jamais la keytab, il ne le vérifie pas.',
      expiresAt: 'Expiration déclarée',
      expiresAtHelp: 'Facultatif, AAAA-MM-JJ : affichée seulement, graal ne l’applique pas.',
      managedPrincipal: 'Principal attribué : {{principal}}',
      managedNoKdc:
        'L’organisation n’a pas de KDC géré : un administrateur le crée dans Kerberos → KDC géré.',
      submit: 'Créer l’identité',
      created: 'Identité {{name}} créée',
      problems: {
        name: 'Minuscules, chiffres, « - » et « _ » (63 au plus), en commençant par une lettre ou un chiffre.',
        principal: 'nom[/instance]@REALM attendu.',
        principalRealm: 'Le principal doit finir par @{{realm}}, le realm choisi.',
        date: 'Une date AAAA-MM-JJ.',
        kvno: 'Un entier positif.',
        secretName: 'Un nom de Secret Kubernetes : minuscules, chiffres, « - » et « . » (253 au plus).',
        secretNameReserved:
          'C’est un nom que graal crée (Secret d’un run, de pull, d’un entrepôt, du KDC) : désignez un Secret à vous.',
        secretKey: 'Une clé de Secret : lettres, chiffres, « - », « _ » et « . » (253 au plus).',
      },
      /** The server's EXPLICIT refusals (`identity-refusals.ts`), displayed under their field. */
      refusals: {
        secretNameReserved:
          'Refusé par le serveur : ce nom est celui d’un Secret que graal crée. Désignez un Secret à vous.',
        secretName: 'Refusé par le serveur : ce n’est pas un nom de Secret Kubernetes.',
        secretNameRequired: 'Le nom du Secret est obligatoire pour cette source.',
        secretKey: 'Refusé par le serveur : ce n’est pas une clé de Secret Kubernetes.',
        secretKeyRequired: 'La clé du Secret est obligatoire pour cette source.',
        content: 'Le contenu est une keytab ou des jetons de délégation.',
        kvno: 'Le kvno déclaré est un entier positif.',
        runNamespace:
          'Le namespace de cette infrastructure est celui des runs de la plateforme : un Secret n’y porte jamais une identité.',
        systemNamespace:
          'Le namespace de cette infrastructure est celui de la plateforme ou un namespace système.',
        sharedNamespace:
          'Une autre infrastructure du même cluster nomme ce namespace : ses runs monteraient aussi vos Secrets. Donnez à cette infrastructure un namespace à elle seule.',
        noNamespace: 'Cette infrastructure n’a pas de namespace propre.',
        shared:
          'Cette infrastructure est partagée entre organisations : choisissez une infrastructure privée.',
        notKubernetes: 'Cette infrastructure n’est pas un cluster Kubernetes.',
        infrastructureUnknown: 'Cette infrastructure n’existe pas dans l’organisation.',
        infrastructureRequired: 'Choisissez l’infrastructure dont le namespace porte le Secret.',
        infrastructureForbidden:
          'Il vous faut le droit de modifier cette infrastructure (/infrastructure/edit) pour y désigner un Secret.',
        realmManaged: 'C’est le realm du KDC géré : choisissez la source « KDC géré ».',
        realmUnknown: 'Ce realm n’existe plus dans l’organisation.',
        principalRealm: 'Refusé par le serveur : le principal n’est pas du realm choisi.',
        noSecretId: 'Une identité « Secret du cluster » ne désigne pas de secret de la plateforme.',
      },
      /** Summary of the operations guide `docs/guides/kerberos-keytab-on-premises.md`, customer cluster side. */
      guide: {
        title: 'Côté cluster : avant de créer l’identité',
        namespace:
          'Un namespace sous PSA restricted, à cette seule infrastructure. N’y mettez QUE les keytabs et jetons destinés à graal : qui peut y créer un pod peut monter n’importe quel Secret du namespace. Un namespace par frontière de confiance.',
        role: 'Le Role du compte du kubeconfig ne porte ni get, ni list, ni watch sur les Secrets : graal ne les lit jamais (create et delete restent, pour les Secrets d’un run). Sur un cluster sous Cilium, ajoutez ciliumnetworkpolicies.',
        secret: 'Posez la keytab vous-même, sans passer par graal :',
        tokens:
          'Jetons de délégation (HDFS seulement) : obtenez-les avec votre propre ticket, puis posez le fichier. graal ne les renouvelle pas ; le principal de l’identité n’est que déclaré.',
        commandSecret: 'Keytab',
        commandTokens: 'Jetons de délégation',
      },
    },
    detail: {
      tabs: { summary: 'Résumé', definition: 'Définition' },
      enctypesObserved: 'Chiffrements observés',
      kvnoObservedAt: 'kvno observé',
      secret: 'Secret',
      infrastructure: 'Infrastructure',
      secretName: 'Secret du cluster',
      content: 'Contenu',
      declared: 'déclaré, non vérifié',
      owner: 'Propriétaire',
      updated: 'Modifiée',
      usedBy: 'Connexions',
      noConnection: 'Aucune connexion ne la désigne.',
      remove: 'Supprimer',
      removeTitle: 'Supprimer l’identité {{name}} ?',
      removeConfirm: 'Les connexions qui la désignent encore bloquent la suppression.',
      removed: 'Identité {{name}} supprimée',
      saved: 'Identité {{name}} enregistrée',
    },
  },
  connection: {
    identity: 'Identité Kerberos',
    identityHelp: 'L’identité du projet sous laquelle les runs s’authentifient ; son realm donne les KDC.',
    identityKafkaHelp: 'Obligatoire pour Kafka : un broker externe ne se déclare qu’en SASL GSSAPI.',
    identityNone: 'Aucune (authentification simple)',
    identityTokens: '{{label}} (jetons de délégation, HDFS seul)',
    identityTokensHdfsOnly:
      'Cette identité porte des jetons de délégation Hadoop : elle ne sert qu’une connexion HDFS.',
    identitiesUnavailable:
      'Identités Kerberos indisponibles sur cette installation : utilisez l’ancien mode.',
    legacy: 'Ancien mode (principal, KDC et keytab sur la connexion)',
    legacyHelp:
      'Déprécié : accepté toute la v1. Convertissez-le en identité Kerberos depuis la page de la connexion.',
    manage: 'Identités Kerberos du projet',
    create: 'Créer une identité Kerberos',
    hint: 'HDFS, métastore Hive et Kafka s’authentifient sous une identité Kerberos du projet.',
    summaryIdentity: 'Identité Kerberos',
    summaryLegacy: 'Ancien mode',
    summaryManaged: 'KDC géré (ancien mode)',
    convert: {
      action: 'Convertir en identité',
      title: 'Convertir {{name}} en identité Kerberos',
      description:
        'graal crée l’identité avec le principal, le realm et la keytab de la connexion, puis la connexion la désigne. Rien n’est perdu : la keytab reste le même secret.',
      name: 'Nom de l’identité',
      realmExisting: 'Realm {{realm}} : déjà déclaré.',
      realmNew: 'Realm {{realm}} : sera déclaré avec les KDC {{kdcs}} (administrateur de l’organisation).',
      sourceKeytab: 'Source : keytab du secret de la connexion.',
      sourceManaged: 'Source : KDC géré de l’organisation.',
      submit: 'Convertir',
      done: '{{name}} désigne maintenant l’identité {{identity}}',
    },
  },
};
