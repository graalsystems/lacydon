// SPDX-License-Identifier: Apache-2.0

/** « Connecter un outil de BI » (ADR 0139). Même forme que sql-endpoint.en.ts. */
export const sqlEndpointFr = {
  button: 'Connecter un outil de BI',
  title: 'Connecter un outil de BI',
  description:
    'Interrogez les tables du lac depuis un outil qui parle le protocole Trino, avec vos propres droits.',
  restartRequired: "L'entrepôt de données doit être redémarré avant qu'un outil puisse s'y connecter.",
  fields: {
    host: 'Hôte',
    port: 'Port',
    catalog: 'Catalogue',
    user: "Nom d'utilisateur",
    password: 'Mot de passe',
  },
  password: 'Un jeton personnel avec la portée de requête du lac.',
  tokensLink: 'Créez-en un dans vos préférences',
  jdbcUrl: 'URL JDBC',
  tools: {
    dbeaver: "DBeaver se connecte avec le pilote JDBC Trino : utilisez l'URL JDBC ci-dessus.",
    powerBi: 'Power BI : il lui faut un pilote ODBC ou un connecteur Trino. Non testé.',
    tableau: 'Tableau : son connecteur Trino utilise le pilote JDBC Trino. Non testé.',
  },
  readOnly:
    'La connexion est en lecture seule. Les écritures, réglages de session et statistiques sont refusés.',
};
