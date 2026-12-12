// SPDX-License-Identifier: Apache-2.0
/**
 * Magasins GÉRÉS non SQL (ADR 0120, 2026-11-14) : Neo4j, Qdrant, Milvus, OpenSearch — liste, création, détail,
 * mise à l'échelle, et la politique des moteurs (administrateur de la plateforme). Branché dans `fr.ts` sous
 * `datastores` ; `datastores.en.ts` porte exactement les mêmes clés.
 */
export const datastoresFr = {
  title: 'Stockage',
  subtitle:
    'Magasins gérés par graal hors SQL : graphe (Neo4j), vecteurs (Qdrant, Milvus) et recherche (OpenSearch), déployés sur une infrastructure de votre organisation.',
  new: 'Nouveau magasin',
  searchPlaceholder: 'Rechercher un magasin…',
  empty: {
    title: 'Aucun magasin',
    description:
      'Créez un magasin graphe, vectoriel ou de recherche : graal le déploie et crée sa connexion dans le projet.',
  },
  columns: {
    name: 'Nom',
    engine: 'Moteur',
    family: 'Famille',
    status: 'État',
    replication: 'Réplication',
    instanceType: 'Type d’instance',
    project: 'Projet',
    updated: 'Modifié',
  },
  families: {
    graph: 'Graphe',
    vector: 'Vecteurs',
    search: 'Recherche',
    unknown: 'Inconnue',
  },
  statuses: {
    running: 'En service',
    starting: 'Démarrage',
    degraded: 'Dégradé',
    stopped: 'Arrêté',
    failed: 'En échec',
    unknown: 'Inconnu',
  },
  engines: {
    neo4j: 'Neo4j',
    milvus: 'Milvus',
    qdrant: 'Qdrant',
    opensearch: 'OpenSearch',
    ecphoria: 'Ecphoria',
  },
  engineHelp: {
    neo4j:
      'Base graphe. Community : une instance ; Enterprise (licence apportée) : un cluster de 3 à 7 serveurs.',
    milvus: 'Base vectorielle en mode autonome, une réplique en v1.',
    qdrant: 'Base vectorielle : des pairs Raft et un facteur de réplication des collections.',
    opensearch: 'Moteur de recherche et de vecteurs : un nœud, ou un cluster de trois nœuds et plus.',
    ecphoria:
      'Mémoire d’agents : recherche hybride (lexicale et vectorielle), faits datés, API REST authentifiée par clés. Un nœud, ou 3 votants Raft et plus.',
  },
  editions: {
    community: 'Community',
    enterprise: 'Enterprise (licence apportée)',
  },
  unavailable: {
    disabled: 'Désactivé par la plateforme.',
    notImplemented: 'Pas encore disponible sur cette installation.',
    imageNotPinned:
      'L’image du moteur n’est pas épinglée par l’opérateur de cette installation : la création répond 501 tant que graal.datastore.<moteur>.image n’est pas fixée à une image par condensat (digest), dans un registre admis. Aucune image n’est livrée par défaut.',
    other: 'Indisponible : {{reason}}',
  },
  replicationShort: '{{replicas}} × · {{copies}} copie(s)',
  replicationLong: '{{replicas}} réplique(s), {{copies}} copie(s) des données',
  form: {
    title: 'Nouveau magasin',
    subtitle:
      'graal déploie le moteur dans le namespace d’une infrastructure de votre organisation, tire ses comptes et crée sa connexion dans le projet.',
    create: 'Créer le magasin',
    created: 'Magasin « {{name}} » créé : il démarre.',
    noInfrastructure: 'Aucune infrastructure ne peut accueillir un magasin géré.',
    replicaOption_one: '{{count}} réplique',
    replicaOption_other: '{{count}} répliques',
    copyOption_one: '{{count}} copie',
    copyOption_other: '{{count}} copies',
    steps: {
      engine: 'Moteur',
      options: 'Options du moteur',
      optionsHelp:
        'Ecphoria : index (fixé à la création) et accès (clés par empreinte, clients externes). Les autres moteurs n’ont rien à fixer ici.',
      engineHelp:
        'Les moteurs que la plateforme autorise pour votre organisation ; les autres restent visibles, avec leur motif.',
      placement: 'Placement',
      placementHelp: 'Où le magasin tourne, avec quelles ressources et quel volume par réplique.',
      replication: 'Réplication',
      replicationHelp:
        'Bornée par la politique de la plateforme. Chaque réplique compte dans les quotas des runs.',
      review: 'Récapitulatif',
      reviewHelp: 'Vérifiez le magasin et son coût avant de le créer.',
    },
    fields: {
      engine: 'Moteur',
      edition: 'Édition',
      editionHelp:
        'Enterprise n’est proposée que si la plateforme a attesté la licence de votre organisation.',
      name: 'Nom',
      project: 'Projet',
      projectHelp:
        'Le projet qui reçoit la connexion gérée du magasin : ses jobs la lient pour lire et écrire.',
      description: 'Description',
      labels: 'Étiquettes',
      infrastructure: 'Infrastructure',
      infrastructureHelp:
        'Seules les infrastructures Kubernetes fiables et privées à votre organisation, avec leur propre namespace, accueillent un magasin géré.',
      instanceType: 'Type d’instance',
      instanceTypeHelp: 'Processeur et mémoire de CHAQUE réplique, parmi les types autorisés sur {{name}}.',
      storageSize: 'Volume par réplique',
      storageSizeHelp: 'Quantité Kubernetes (10Gi, 500Mi, 1Ti). Vide : 10Gi.',
      storageClass: 'Classe de stockage',
      storageClassHelp:
        'Classe du volume persistant : stockage Ceph (RBD, csi-rbd-sc sur la plateforme), jamais un disque local.',
      replicas: 'Répliques',
      replicasHelp:
        'Membres du cluster rendu par graal : de {{min}} à {{max}} ; valeurs interdites : {{forbidden}}.',
      copies: 'Copies des données',
      copiesHelp:
        'Facteur de réplication par défaut des collections ou index : {{max}} au plus, et pas plus que les répliques.',
      copiesNone: 'Ce moteur (ou cette édition) ne réplique pas ses données : une copie.',
    },
    noOptions: 'Ce moteur n’a pas d’option à fixer ici : passez à l’étape suivante.',
    noReplication: {
      neo4j: 'Neo4j Community tourne en une seule instance, sans réplication.',
      milvus: 'Milvus tourne en mode autonome en v1 : une réplique, sans réplication.',
      default: 'Ce moteur ne réplique pas ses données ici.',
    },
    errors: {
      engine: 'Choisissez un moteur disponible.',
      edition: 'Cette édition n’est pas autorisée pour votre organisation.',
      replicasRange: 'Entre {{min}} et {{max}} répliques.',
      replicasForbidden: '{{value}} répliques ne forment pas de quorum pour ce moteur.',
      copiesRange: 'Entre 1 et {{max}} copies.',
      copiesAboveReplicas: 'Pas plus de copies que de répliques ({{replicas}}).',
      server: 'Refusé par le serveur : voir le message ci-dessus.',
    },
  },
  ecphoria: {
    immutableNote:
      'Le fournisseur de vecteurs et le profil lexical se fixent maintenant : ils ne se changent plus ensuite (l’index vectoriel en dépend). Les clés et les clients externes restent modifiables.',
    fingerprintHelp:
      'Une clé cliente se déclare par son empreinte SHA-256, jamais par le secret : calculez-la avec  {{command}}  (le secret reste chez le client). La plateforme ne détient jamais la clé d’un client externe.',
    immutable:
      'Le fournisseur de vecteurs, le modèle, la dimension et le profil lexical ne se changent pas après la création : l’index vectoriel déjà construit en dépend.',
    save: 'Enregistrer les clés et clients',
    restartNote:
      'Enregistrer re-rend le Secret des clés et la politique réseau du magasin, puis redémarre ses pods une fois ; un enregistrement sans changement ne redémarre rien.',
    noKeys: 'Aucune clé cliente déclarée.',
    noClients: 'Aucun client externe déclaré.',
    fields: {
      provider: 'Fournisseur de vecteurs',
      providerHelp: 'Qui calcule les vecteurs ; « aucun » : recherche lexicale seule.',
      lexical: 'Profil lexical',
      lexicalHelp: 'Analyse des textes pour la recherche lexicale.',
      model: 'Modèle',
      modelHelp: 'Laissé vide : le modèle propre au moteur.',
      dimension: 'Dimension',
      dimensionHelp: 'Entier de 1 à {{max}} ; vide : celle du moteur.',
      providerUrl: 'Adresse du fournisseur',
      providerUrlHelp: 'http(s) ; le magasin n’ouvre sa sortie que vers le port de cette adresse.',
      clientKeys: 'Clés clientes',
      clientKeysHelp:
        'Nom, rôle et empreinte SHA-256 (64 caractères hexadécimaux) de chaque clé acceptée par le magasin. Obtenir l’empreinte : {{command}}',
      externalClients: 'Clients externes',
      externalClientsHelp:
        'Pods d’autres espaces de noms admis sur le port client du magasin : l’espace de noms et des étiquettes de pods (clé=valeur, séparées par des virgules) ; les étiquettes sont obligatoires.',
    },
    columns: {
      keyName: 'Nom de la clé',
      keyRole: 'Rôle de la clé',
      fingerprint: 'Empreinte SHA-256',
      namespace: 'Espace de noms',
      podLabels: 'Étiquettes de pods',
    },
    providers: {
      none: 'Aucun (lexical seul)',
      ollama: 'Ollama',
      openai_compatible: 'Compatible OpenAI',
      local: 'Local (dans le moteur)',
    },
    lexicalProfiles: { default: 'Par défaut', multilingual: 'Multilingue' },
    roles: { reader: 'Lecture', writer: 'Écriture', service: 'Service', admin: 'Administration' },
    secrets: {
      title: 'Secrets disponibles',
      help: 'Les noms seulement, jamais les valeurs. Un job lie la clé de lecture (rôle « source ») ou d’écriture (rôle « destination ») par une liaison de connexion ; la clé d’administration n’est jamais liable.',
      read: 'Clé en lecture seule — liable par un job (rôle source, droit /datastore/read)',
      write: 'Clé d’écriture — liable par un job (rôle destination, droit /datastore/edit)',
      admin: 'Clé d’administration — détenue par la plateforme, jamais liable',
    },
    errors: {
      provider: 'Fournisseur inconnu.',
      lexical: 'Profil lexical inconnu.',
      dimension: 'Un entier de 1 à {{max}}.',
      providerUrl: 'Une adresse http(s) sans espace ni guillemet.',
      providerUrlRequired: 'Ce fournisseur exige son adresse.',
      tooManyKeys: '{{max}} clés au plus.',
      keyName:
        'Clé {{row}} : nom de 1 à 63 minuscules, chiffres, « - » ou « _ », commençant et finissant par une lettre ou un chiffre.',
      keyDuplicate: 'Clé {{row}} : le nom « {{name}} » est déjà pris.',
      keyRole: 'Clé {{row}} : rôle inconnu.',
      fingerprint:
        'Clé {{row}} : l’empreinte est le SHA-256 du secret, 64 caractères hexadécimaux en minuscules (jamais le secret).',
      tooManyClients: '{{max}} clients externes au plus.',
      namespace:
        'Client {{row}} : espace de noms invalide (minuscules, chiffres et « - », 63 caractères au plus).',
      podLabels:
        'Client {{row}} : étiquettes de pods obligatoires, sous la forme clé=valeur,clé=valeur (un sélecteur vide ouvrirait tout l’espace de noms).',
      podLabelsMax: 'Client {{row}} : {{max}} étiquettes au plus.',
    },
  },
  cost: {
    title: 'Coût',
    formula_one: '{{count}} réplique × {{instanceType}} ({{perReplica}}) = {{total}}',
    formula_other: '{{count}} répliques × {{instanceType}} ({{perReplica}}) = {{total}}',
    unknownInstance_one: '{{count}} réplique × {{instanceType}} (gabarit inconnu du catalogue)',
    unknownInstance_other: '{{count}} répliques × {{instanceType}} (gabarit inconnu du catalogue)',
    storage_one: 'Volume : {{count}} × {{storageSize}} = {{total}}',
    storage_other: 'Volume : {{count}} × {{storageSize}} = {{total}}',
    quota:
      'Chaque réplique compte dans les quotas des runs de l’organisation (vCPU et mémoire) ; un magasin arrêté n’y compte plus.',
  },
  power: {
    start: 'Démarrer',
    stop: 'Arrêter',
    starting: '« {{name}} » démarre.',
    stopping: '« {{name}} » s’arrête : ses volumes sont gardés.',
    startFailed: 'Démarrage refusé',
    stopFailed: 'Arrêt refusé',
  },
  delete: {
    action: 'Supprimer',
    title: 'Supprimer « {{name}} » ?',
    description:
      'Le magasin, sa connexion gérée et ses comptes sont retirés. Ses volumes sont gardés, sauf si vous cochez la case.',
    purge: 'Supprimer aussi les volumes',
    purgeHelp: 'Les données sont effacées, sans retour possible.',
    confirmName: 'Saisissez « {{name}} » pour confirmer',
    confirm: 'Supprimer le magasin',
    confirmPurge: 'Supprimer le magasin et ses données',
    deleted: 'Magasin « {{name}} » supprimé, volumes gardés.',
    purged: 'Magasin « {{name}} » et ses données supprimés.',
  },
  detail: {
    saved: 'Magasin enregistré.',
    tabs: {
      summary: 'Résumé',
      access: 'Accès',
      clients: 'Clés et clients',
      scale: 'Réplication',
      logs: 'Journal',
      inspect: 'Contenu',
      definition: 'Définition',
    },
    identifier: 'Identifiant',
    version: 'Version',
    connection: 'Connexion gérée',
    noConnection: 'Pas encore créée',
    replicationFactor: 'Facteur de réplication (collections)',
    owner: 'Propriétaire',
    created: 'Créé',
    updated: 'Modifié',
    credentialsNote:
      'graal tire deux comptes, tous deux gardés par la plateforme : un en lecture seule, remis aux jobs dont l’identité peut lire le magasin, et un en écriture, remis à celles qui peuvent le modifier. Aucun n’est affiché ni lisible comme secret.',
    credentialsNoteCommunity:
      'Neo4j Community n’a qu’un compte, gardé par la plateforme : il n’est remis qu’aux jobs dont l’identité peut modifier le magasin, même pour lire. Aucun secret n’est affiché.',
  },
  endpoints: {
    title: 'Adresses',
    description: 'Joignables dans le cluster seulement, en TLS sur le certificat du magasin.',
    name: 'Nom',
    protocol: 'Protocole',
    address: 'Hôte et port',
    url: 'URL',
    empty: {
      title: 'Aucune adresse',
      description: 'Les adresses apparaissent une fois le magasin déployé.',
    },
  },
  certificate: {
    title: 'Certificat',
    help: 'Certificat auto-signé du magasin (public), à épingler par un client qui le joint en TLS.',
    label: 'PEM',
    none: 'Pas encore de certificat : il est posé au déploiement.',
  },
  scale: {
    submit: 'Mettre à l’échelle',
    noScaleDown:
      'La descente d’échelle n’est pas encore prouvée pour ce moteur : seules les valeurs égales ou supérieures aux répliques en place sont proposées.',
    quota:
      'Une montée d’échelle passe par les quotas des runs ; la nouvelle réplique rejoint le cluster en place.',
  },
  logs: {
    empty: 'Aucune ligne de journal pour l’instant.',
  },
  inspect: {
    title: 'Contenu',
    description: 'Collections, index ou labels, lus avec le compte en lecture seule.',
    summary_one: '{{count}} objet, lu en {{elapsed}} ms.',
    summary_other: '{{count}} objets, lus en {{elapsed}} ms.',
    summaryTruncated_one: '{{count}} objet (liste tronquée), lu en {{elapsed}} ms.',
    summaryTruncated_other: '{{count}} objets (liste tronquée), lus en {{elapsed}} ms.',
    searchPlaceholder: 'Rechercher un objet…',
    columns: {
      name: 'Nom',
      kind: 'Nature',
      properties: 'Propriétés',
    },
    kinds: {
      collection: 'Collection',
      index: 'Index',
      label: 'Label',
      relationship: 'Relation',
      other: 'Autre',
    },
    empty: {
      title: 'Magasin vide',
      description: 'Aucune collection, aucun index ni label pour l’instant.',
    },
  },
  policy: {
    title: 'Moteurs de stockage',
    subtitle:
      'Politique effective pour l’organisation {{tenant}} : moteurs autorisés et bornes de la réplication. Réservé à l’administrateur de la plateforme.',
    detailSubtitle: 'Politique par défaut de la plateforme, et surcharge pour l’organisation {{tenant}}.',
    columns: {
      engine: 'Moteur',
      availability: 'Disponibilité',
      replicas: 'Répliques min · défaut · max',
      copies: 'Copies max',
      capability: 'Capacité du moteur',
      editions: 'Éditions',
      scope: 'Portée',
    },
    capabilityShort: 'jusqu’à {{max}} réplique(s), {{copies}} copie(s)',
    availability: {
      available: 'Disponible',
      disabled: 'Désactivé',
      notImplemented: 'Pas encore servi',
      imageNotPinned: 'Image non épinglée',
      other: 'Indisponible',
    },
    scopes: {
      default: 'Défaut de la plateforme',
      tenant: 'Surcharge de l’organisation',
    },
    reason: 'Motif',
    tabs: {
      summary: 'Résumé',
      tenant: 'Organisation {{tenant}}',
      default: 'Défaut de la plateforme',
    },
    capability: {
      maxReplicas: 'Répliques au plus (moteur)',
      forbidden: 'Valeurs interdites',
      copies: 'Copies',
      copiesUpTo: 'jusqu’à {{max}}',
      noCopies: 'aucune réplication des données',
      scaleDown: 'Descente d’échelle',
      yes: 'Oui',
      no: 'Non, pas encore prouvée',
    },
    licence: {
      reference: 'Licence Neo4j Enterprise',
      none: 'Aucune licence attestée',
      attestedBy: 'Attestée par',
      attestedAt: 'Attestée le',
      help: 'L’attestation est une déclaration de l’administrateur de la plateforme (référence, auteur, date), pas une vérification technique de la licence.',
    },
    notes: {
      tenant: 'Cette organisation a sa propre politique pour ce moteur.',
      tenantInherited:
        'L’organisation {{tenant}} suit la politique par défaut : enregistrer ici crée sa surcharge, à partir des valeurs en vigueur.',
      default: 'La politique par défaut s’applique à toute organisation sans surcharge.',
      defaultInherited:
        'L’organisation {{tenant}} a sa propre politique : le formulaire part des valeurs en vigueur pour elle, pas de la politique par défaut (le contrat ne la rend pas ici).',
    },
    fields: {
      enabled: 'Moteur activé',
      enabledHelp:
        'Désactivé, il reste visible à la création, grisé, et sa création répond « fonction indisponible ».',
      minReplicas: 'Répliques au moins',
      defaultReplicas: 'Répliques par défaut',
      maxReplicas: 'Répliques au plus',
      maxReplicasHelp: 'Le moteur en supporte {{max}} au plus ; valeurs interdites : {{forbidden}}.',
      maxCopies: 'Copies au plus',
      maxCopiesHelp: 'Le moteur en supporte {{max}} au plus, et jamais plus que les répliques.',
      community: 'Édition Community autorisée',
      enterprise: 'Édition Enterprise autorisée',
      enterpriseHelp: 'Exige une licence apportée par l’organisation (BYOL), attestée ci-dessous.',
      licenceReference: 'Référence de la licence Enterprise',
      licenceReferenceHelp:
        'graal enregistre qui l’atteste et quand. Une attestation, pas une vérification technique.',
    },
    errors: {
      min: 'Au moins 1.',
      capacity: 'Le moteur en supporte {{max}} au plus.',
      belowMin: 'Pas moins que les répliques au moins.',
      defaultRange: 'Entre {{min}} et {{max}}.',
      forbidden: '{{value}} répliques ne forment pas de quorum.',
      copies: 'Entre 1 et {{max}}.',
      noEdition: 'Autorisez au moins une édition.',
      licenceRequired: 'Enterprise exige la référence de la licence.',
      tooLong: '255 caractères au plus.',
    },
    saveTenant: 'Enregistrer pour l’organisation',
    saveDefault: 'Enregistrer le défaut',
    savedTenant: 'Politique de l’organisation {{tenant}} enregistrée.',
    savedDefault: 'Politique par défaut enregistrée.',
    reset: 'Revenir au défaut',
    resetHelp: 'Retire la surcharge de cette organisation (et l’attestation de licence qu’elle porte).',
    resetDone: 'L’organisation {{tenant}} suit de nouveau la politique par défaut.',
    resetFailed: 'Retrait refusé',
  },
} as const;
