// SPDX-License-Identifier: Apache-2.0
// Génère, depuis les jeux Iconify installés en devDependencies (`@iconify-json/<jeu>`) :
//   - `src/components/ui/tech-icons.data.ts` : le corps SVG des SEULES icônes listées dans ICONS ;
//   - `public/THIRD_PARTY_NOTICES.txt` : licence et attribution de chaque jeu, livré avec la console
//     (servi à `/THIRD_PARTY_NOTICES.txt`, lié depuis le menu utilisateur).
//
//   pnpm -C web/apps/console exec node scripts/gen-tech-icons.mjs
//   pnpm -C web/apps/console exec prettier --write src/components/ui/tech-icons.data.ts
//
// Aucun CDN à l'exécution (la CSP de la console l'interdit ; la console legacy chargeait Iconify depuis le
// réseau) : les tracés sont copiés au build, et seules les icônes listées ici entrent dans le bundle.
// Les paquets sont lus comme DONNÉES (`icons.json`, `info.json`), jamais exécutés. À chaque montée de
// version d'un jeu : relire sa licence (`info.json`) et la table COPYRIGHTS ci-dessous.
import { readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const console_ = fileURLToPath(new URL('..', import.meta.url));
const require = createRequire(new URL('../package.json', import.meta.url));

/**
 * Icônes embarquées : exactement celles de la console legacy (`platform/application/ui/src/app`,
 * `<span class="iconify-inline" data-icon="…">`), à leur place d'origine — voir `tech-icon.tsx` pour la
 * correspondance type → icône. Les trois dernières n'existaient pas dans le legacy (types apparus depuis).
 */
const ICONS = [
  // runtime-icon.component.html + job-new.component.html (types de job, espaces de travail, moteurs)
  'cib:apache-spark',
  'bx:bxl-python',
  'cib:pytorch',
  'ic:outline-code-off',
  'cib:tensorflow',
  'cib:apache-flink',
  'simple-icons:dask',
  'file-icons:sas',
  'file-icons:knime',
  'simple-icons:dbt',
  'simple-icons:scikitlearn',
  'codicon:terminal-bash',
  'simple-icons:apachehadoop',
  'simple-icons:apachehive',
  'simple-icons:apachepulsar',
  'cib:apache',
  'file-icons:akka',
  'cib:spring',
  'vscode-icons:file-type-vscode',
  'cib:jupyter',
  'simple-icons:metabase',
  'simple-icons:grafana',
  'simple-icons:trino',
  'simple-icons:apachekafka',
  'simple-icons:clickhouse',
  'simple-icons:apachedruid',
  'logos:mariadb-icon',
  'logos:mysql',
  'logos:postgresql',
  'carbon:ibm-db2-alt',
  'logos:snowflake-icon',
  'logos:microsoft-azure',
  'logos:oracle',
  'eos-icons:database-migration',
  'simple-icons:docker',
  // datawarehouse-new.component.html (moteurs que la nouvelle console ne crée pas, gardés pour la lecture)
  'simple-icons:mongodb',
  'simple-icons:apachecassandra',
  'cib:redis',
  'simple-icons:influxdb',
  // stream-new.component.html (le legacy écrivait `simple-icons:rabbitmqr`, coquille : aucune icône ne s'affichait)
  'simple-icons:mqtt',
  'simple-icons:rabbitmq',
  'icon-park-outline:change',
  'logos:aws-sqs',
  'mdi:microsoft-azure',
  // endpoint-icon.component.html
  'simple-icons:mlflow',
  'file-icons:test-generic',
  // infra-icon.component.html
  'logos:aws',
  'logos:google-cloud',
  'simple-icons:scaleway',
  'simple-icons:ovh',
  'simple-icons:hetzner',
  // bucket-icon / bucket-new / endpoint-new (stockage) : connexions et buckets
  'mdi:aws',
  'arcticons:ftpclient',
  'ic:baseline-http',
  // nav et recherche legacy (« Data Warehouses ») : icône de la famille entrepôt
  'maki:warehouse',
  // Sans équivalent legacy (types apparus depuis) : simple-icons, comme le reste des monochromes.
  'simple-icons:ray',
  'simple-icons:apacheairflow',
  'simple-icons:rstudioide',
  // ADR 0110 (2026-11-05) : le type de job dlt. Le logo dltHub de simple-icons est un logotype (texte
  // « dltHub » dans un carré de 24) : illisible à 16 px. Pictogramme monochrome d'un pipeline à la place (2026-11-06).
  'carbon:data-refinery',
];

/**
 * Titulaires des droits, relevés dans le LICENSE amont de chaque jeu (le paquet @iconify-json n'en livre
 * pas) le 2026-11-01. `attribution` : la licence exige de créditer (CC BY, CC BY-SA) ou de reproduire la
 * notice (MIT, ISC, Apache-2.0).
 */
const COPYRIGHTS = {
  logos: { notice: 'Gil Barbara and contributors, https://github.com/gilbarbara/logos', attribution: false },
  cib: {
    notice:
      'creativeLabs Łukasz Holeczek (CoreUI Icons, brand icons), https://github.com/coreui/coreui-icons — les icônes de marque (cib) sont publiées sous CC0 1.0 ; le reste de CoreUI Icons Free est CC BY 4.0',
    attribution: false,
  },
  'simple-icons': {
    notice: 'Simple Icons Collaborators, https://github.com/simple-icons/simple-icons',
    attribution: false,
  },
  'file-icons': { notice: 'Copyright (c) 2016-2021, John Gardner', attribution: true },
  carbon: { notice: 'Copyright 2015 IBM Corp.', attribution: true },
  mdi: { notice: 'Pictogrammers (Material Design Icons), https://pictogrammers.com', attribution: true },
  codicon: { notice: 'Copyright (c) Microsoft Corporation (Codicons)', attribution: true },
  'vscode-icons': { notice: 'Copyright The vscode-icons Contributors', attribution: true },
  'eos-icons': { notice: 'Copyright (c) 2020 SUSE Software Solutions Germany GmbH', attribution: true },
  maki: { notice: 'Mapbox, https://github.com/mapbox/maki', attribution: false },
  bx: { notice: 'Copyright (c) 2015-2021 Aniket Suvarna (Boxicons)', attribution: true },
  ic: {
    notice: 'Material Design Authors (Google), https://github.com/material-icons/material-icons',
    attribution: true,
  },
  arcticons: {
    notice: 'Donnnno and the Arcticons Team, https://github.com/Arcticons-Team/Arcticons',
    attribution: true,
  },
  'icon-park-outline': { notice: 'Copyright 2019-present Bytedance Inc. (IconPark)', attribution: true },
};

const MIT = `Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
associated documentation files (the "Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the
following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial
portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT
LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO
EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE
USE OR OTHER DEALINGS IN THE SOFTWARE.`;

const ISC = `Permission to use, copy, modify, and/or distribute this software for any purpose with or without fee
is hereby granted, provided that the above copyright notice and this permission notice appear in all
copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES WITH REGARD TO THIS SOFTWARE
INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF
USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.`;

const LICENSE_TERMS = {
  'CC0-1.0': 'Dédié au domaine public (CC0 1.0) : https://creativecommons.org/publicdomain/zero/1.0/',
  MIT,
  ISC,
  'Apache-2.0':
    'Licensed under the Apache License, Version 2.0 — texte complet en fin de fichier et sur https://www.apache.org/licenses/LICENSE-2.0',
  'CC-BY-4.0':
    'Licensed under Creative Commons Attribution 4.0 International: https://creativecommons.org/licenses/by/4.0/ — icônes reproduites sans modification.',
  'CC-BY-SA-4.0':
    'Licensed under Creative Commons Attribution-ShareAlike 4.0 International: https://creativecommons.org/licenses/by-sa/4.0/ — icône reproduite sans modification ; toute adaptation de cette icône reste sous CC BY-SA 4.0.',
};

const sets = new Map();
function loadSet(prefix) {
  if (!sets.has(prefix)) {
    const dir = dirname(require.resolve(`@iconify-json/${prefix}/package.json`));
    const read = (file) => JSON.parse(readFileSync(`${dir}/${file}`, 'utf8'));
    sets.set(prefix, {
      icons: read('icons.json'),
      info: read('info.json'),
      version: read('package.json').version,
    });
  }
  return sets.get(prefix);
}

const out = [];
const used = new Map();
for (const id of ICONS) {
  const [prefix, name] = id.split(':');
  const { icons, info } = loadSet(prefix);
  const icon = icons.icons[name];
  if (!icon) throw new Error(`icône absente : ${id}`);
  const width = icon.width ?? icons.width ?? 16;
  const height = icon.height ?? icons.height ?? 16;
  const ids = [...icon.body.matchAll(/\bid="([^"]+)"/gu)].map((match) => match[1]);
  // Un corps qui porterait une fonction de couleur CSS serait refusé par le lint (et n'est pas attendu).
  if (/\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch)\(/u.test(icon.body))
    throw new Error(`fonction de couleur : ${id}`);
  out.push(
    `  '${id}': {\n` +
      `    set: '${prefix}',\n` +
      `    width: ${width},\n` +
      `    height: ${height},\n` +
      `    palette: ${info.palette === true},\n` +
      (ids.length > 0 ? `    ids: ${JSON.stringify(ids)},\n` : '') +
      `    body: ${JSON.stringify(icon.body)},\n` +
      `  },`,
  );
  used.set(prefix, [...(used.get(prefix) ?? []), name]);
}

const setEntries = [...used.keys()].map((prefix) => {
  const { info, version } = sets.get(prefix);
  const copyright = COPYRIGHTS[prefix];
  if (!copyright) throw new Error(`titulaire inconnu pour le jeu ${prefix} : compléter COPYRIGHTS`);
  if (!LICENSE_TERMS[info.license.spdx])
    throw new Error(`licence non arbitrée : ${prefix} ${info.license.spdx}`);
  return { prefix, info, version, copyright };
});

const data = `/**
 * Logos des technologies — GÉNÉRÉ par \`scripts/gen-tech-icons.mjs\`, ne pas éditer à la main.
 *
 * Source : jeux Iconify installés en devDependencies (\`@iconify-json/<jeu>\`), copiés au build — aucun CDN à
 * l'exécution. Ce sont les icônes de la console legacy, à la même place (correspondance : \`tech-icon.tsx\`).
 * Licences et attributions : \`public/THIRD_PARTY_NOTICES.txt\` (généré avec ce fichier).
 *
 * **Couleurs** : les jeux à palette (\`palette: true\` — SVG Logos, vscode-icons) gardent les couleurs de leur
 * marque, comme dans la console legacy. La règle « couleurs uniquement via tokens » vaut pour les couleurs
 * d'INTERFACE, pas pour l'œuvre d'un tiers : un logo recoloré ne serait plus le logo. Les autres jeux sont
 * monochromes (\`currentColor\`) et prennent la couleur du token posé par l'appelant.
 *
 * **Marques** : ces logos sont des marques de leurs détenteurs. graal ne s'en sert qu'à titre NOMINATIF —
 * désigner la technologie qu'une charge de travail exécute —, sans modification du tracé, sans laisser
 * entendre un partenariat ni une approbation.
 */
export type IconSetId = ${setEntries.map((entry) => `'${entry.prefix}'`).join(' | ')};

export type IconSet = {
  name: string;
  version: string;
  /** SPDX, lu dans \`info.json\` du jeu. */
  license: string;
  licenseUrl?: string;
  author: string;
  url?: string;
};

export type TechLogoData = {
  set: IconSetId;
  /** \`viewBox="0 0 width height"\`. */
  width: number;
  height: number;
  /** Jeu à palette : le logo garde ses couleurs de marque. Sinon \`currentColor\`. */
  palette: boolean;
  /** Identifiants internes (dégradés, masques) à rendre uniques par instance. */
  ids?: readonly string[];
  body: string;
};

export const ICON_SETS: Record<IconSetId, IconSet> = {
${setEntries
  .map(
    ({ prefix, info, version }) =>
      `  '${prefix}': {\n` +
      `    name: ${JSON.stringify(info.name)},\n` +
      `    version: '${version}',\n` +
      `    license: '${info.license.spdx}',\n` +
      (info.license.url ? `    licenseUrl: ${JSON.stringify(info.license.url)},\n` : '') +
      `    author: ${JSON.stringify(info.author.name)},\n` +
      (info.author.url ? `    url: ${JSON.stringify(info.author.url)},\n` : '') +
      `  },`,
  )
  .join('\n')}
};

export const TECH_LOGOS = {
${out.join('\n')}
} as const satisfies Record<string, TechLogoData>;

export type TechId = keyof typeof TECH_LOGOS;
`;

const rule = '-'.repeat(100);
const notices = `graal console — avis de tiers (logos des technologies)
${rule}

La console embarque, copiées au build, les icônes ci-dessous. Elles sont reproduites sans modification de
leur tracé. Fichier généré par scripts/gen-tech-icons.mjs, ne pas éditer à la main.

MARQUES. Les logos de produits et de projets (Apache Spark, Apache Kafka, PostgreSQL, MySQL, MariaDB,
Oracle, Snowflake, Microsoft Azure, Amazon Web Services, Google Cloud, Docker, Jupyter, TensorFlow,
PyTorch, Trino, SAS, KNIME, dbt, Visual Studio Code, etc.) sont des marques de leurs détenteurs respectifs.
graal ne s'en sert que pour désigner la technologie qu'une charge de travail exécute (usage nominatif) ;
leur présence n'implique ni partenariat ni approbation. Les licences ci-dessous portent sur le dessin des
icônes, pas sur les marques.

STARBURST. Le logo Starburst (src/assets/tech/starburst.png, repris de la console legacy) est une marque
de Starburst Data, Inc. ; il n'est couvert par aucune licence libre et sert au même usage nominatif.

${setEntries
  .map(({ prefix, info, version, copyright }) => {
    const terms = LICENSE_TERMS[info.license.spdx];
    return `${rule}
${info.name} (préfixe Iconify « ${prefix} », @iconify-json/${prefix} ${version})
Licence : ${info.license.title} (${info.license.spdx})${info.license.url ? ` — ${info.license.url}` : ''}
Auteur : ${info.author.name}${info.author.url ? ` — ${info.author.url}` : ''}
${copyright.notice}
Icônes utilisées : ${used.get(prefix).join(', ')}
${copyright.attribution ? 'Attribution requise par la licence : cette notice.\n' : ''}
${terms}
`;
  })
  .join('\n')}
${rule}
APACHE LICENSE 2.0 (Carbon, Material Design Icons, Google Material Icons, IconPark)
${rule}

${readFileSync(new URL('./apache-2.0.txt', import.meta.url), 'utf8').trim()}
`;

writeFileSync(`${console_}src/components/ui/tech-icons.data.ts`, data);
writeFileSync(`${console_}public/THIRD_PARTY_NOTICES.txt`, notices);
process.stdout.write(
  `${ICONS.length} icônes (${setEntries.length} jeux) écrites dans tech-icons.data.ts et THIRD_PARTY_NOTICES.txt\n`,
);
