// SPDX-License-Identifier: Apache-2.0
// Generates, from the Iconify sets installed as devDependencies (`@iconify-json/<jeu>`):
//   - `src/components/ui/tech-icons.data.ts`: the SVG body of ONLY the icons listed in ICONS;
//   - `public/THIRD_PARTY_NOTICES.txt`: license and attribution of each set, shipped with the console
//     (served at `/THIRD_PARTY_NOTICES.txt`, linked from the user menu).
//
//   pnpm -C web/apps/console exec node scripts/gen-tech-icons.mjs
//   pnpm -C web/apps/console exec prettier --write src/components/ui/tech-icons.data.ts
//
// No CDN at runtime (the console CSP forbids it; the legacy console loaded Iconify from the
// network): the paths are copied at build time, and only the icons listed here enter the bundle.
// The packages are read as DATA (`icons.json`, `info.json`), never executed. At each version
// upgrade of a set: re-read its license (`info.json`) and the COPYRIGHTS table below.
import { readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const console_ = fileURLToPath(new URL('..', import.meta.url));
const require = createRequire(new URL('../package.json', import.meta.url));

/**
 * Embedded icons: exactly those of the legacy console (`platform/application/ui/src/app`,
 * `<span class="iconify-inline" data-icon="…">`), in their original place — see `tech-icon.tsx` for the
 * type → icon mapping. The last three did not exist in the legacy (types that appeared since).
 */
const ICONS = [
  // runtime-icon.component.html + job-new.component.html (job types, workspaces, engines)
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
  // datawarehouse-new.component.html (engines the new console does not create, kept for reading)
  'simple-icons:mongodb',
  'simple-icons:apachecassandra',
  'cib:redis',
  'simple-icons:influxdb',
  // stream-new.component.html (the legacy wrote `simple-icons:rabbitmqr`, a typo: no icon was displayed)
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
  // bucket-icon / bucket-new / endpoint-new (storage): connections and buckets
  'mdi:aws',
  'arcticons:ftpclient',
  'ic:baseline-http',
  // legacy nav and search ("Data Warehouses"): icon of the warehouse family
  'maki:warehouse',
  // No legacy equivalent (types that appeared since): simple-icons, like the other monochrome ones.
  'simple-icons:ray',
  'simple-icons:apacheairflow',
  'simple-icons:rstudioide',
  // ADR 0110 (2026-11-05): the dlt job type. The dltHub logo of simple-icons is a logotype (text
  // "dltHub" in a 24 square): unreadable at 16 px. A monochrome pipeline pictogram instead (2026-11-06).
  'carbon:data-refinery',
];

/**
 * Rights holders, taken from the upstream LICENSE of each set (the @iconify-json package does not ship
 * any) on 2026-11-01. `attribution`: the license requires crediting (CC BY, CC BY-SA) or reproducing the
 * notice (MIT, ISC, Apache-2.0).
 */
const COPYRIGHTS = {
  logos: { notice: 'Gil Barbara and contributors, https://github.com/gilbarbara/logos', attribution: false },
  cib: {
    notice:
      'creativeLabs Łukasz Holeczek (CoreUI Icons, brand icons), https://github.com/coreui/coreui-icons — the brand icons (cib) are released under CC0 1.0; the rest of CoreUI Icons Free is CC BY 4.0',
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
  'CC0-1.0': 'Dedicated to the public domain (CC0 1.0): https://creativecommons.org/publicdomain/zero/1.0/',
  MIT,
  ISC,
  'Apache-2.0':
    'Licensed under the Apache License, Version 2.0 — full text at the end of the file and at https://www.apache.org/licenses/LICENSE-2.0',
  'CC-BY-4.0':
    'Licensed under Creative Commons Attribution 4.0 International: https://creativecommons.org/licenses/by/4.0/ — icons reproduced without modification.',
  'CC-BY-SA-4.0':
    'Licensed under Creative Commons Attribution-ShareAlike 4.0 International: https://creativecommons.org/licenses/by-sa/4.0/ — icon reproduced without modification; any adaptation of this icon remains under CC BY-SA 4.0.',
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
  if (!icon) throw new Error(`missing icon: ${id}`);
  const width = icon.width ?? icons.width ?? 16;
  const height = icon.height ?? icons.height ?? 16;
  const ids = [...icon.body.matchAll(/\bid="([^"]+)"/gu)].map((match) => match[1]);
  // A body carrying a CSS color function would be refused by the lint (and is not expected).
  if (/\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch)\(/u.test(icon.body))
    throw new Error(`color function: ${id}`);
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
  if (!copyright) throw new Error(`unknown rights holder for set ${prefix}: complete COPYRIGHTS`);
  if (!LICENSE_TERMS[info.license.spdx])
    throw new Error(`license not decided: ${prefix} ${info.license.spdx}`);
  return { prefix, info, version, copyright };
});

const data = `/**
 * Technology logos — GENERATED by \`scripts/gen-tech-icons.mjs\`, do not edit by hand.
 *
 * Source: Iconify sets installed as devDependencies (\`@iconify-json/<set>\`), copied at build time — no CDN at
 * run time. These are the icons of the legacy console, in the same place (mapping: \`tech-icon.tsx\`).
 * Licenses and attributions: \`public/THIRD_PARTY_NOTICES.txt\` (generated with this file).
 *
 * **Colors**: palette sets (\`palette: true\` — SVG Logos, vscode-icons) keep the colors of their
 * brand, as in the legacy console. The rule "colors only through tokens" applies to INTERFACE
 * colors, not to a third party's work: a recolored logo would no longer be the logo. The other sets are
 * monochrome (\`currentColor\`) and take the color of the token set by the caller.
 *
 * **Trademarks**: these logos are trademarks of their owners. graal uses them only NOMINATIVELY —
 * to designate the technology a workload runs —, without altering the artwork, and without implying
 * any partnership or endorsement.
 */
export type IconSetId = ${setEntries.map((entry) => `'${entry.prefix}'`).join(' | ')};

export type IconSet = {
  name: string;
  version: string;
  /** SPDX, read from the set's \`info.json\`. */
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
  /** Palette set: the logo keeps its brand colors. Otherwise \`currentColor\`. */
  palette: boolean;
  /** Internal ids (gradients, masks) to make unique per instance. */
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
const notices = `graal console — third-party notices (technology logos)
${rule}

The console ships, copied at build time, the icons below. They are reproduced without modification of
their artwork. File generated by scripts/gen-tech-icons.mjs, do not edit by hand.

TRADEMARKS. The product and project logos (Apache Spark, Apache Kafka, PostgreSQL, MySQL, MariaDB,
Oracle, Snowflake, Microsoft Azure, Amazon Web Services, Google Cloud, Docker, Jupyter, TensorFlow,
PyTorch, Trino, SAS, KNIME, dbt, Visual Studio Code, etc.) are trademarks of their respective owners.
graal uses them only to designate the technology a workload runs (nominative use);
their presence implies neither partnership nor endorsement. The licenses below cover the drawing of the
icons, not the trademarks.

STARBURST. The Starburst logo (src/assets/tech/starburst.png, taken from the legacy console) is a trademark
of Starburst Data, Inc.; it is not covered by any free license and serves the same nominative use.

${setEntries
  .map(({ prefix, info, version, copyright }) => {
    const terms = LICENSE_TERMS[info.license.spdx];
    return `${rule}
${info.name} (Iconify prefix "${prefix}", @iconify-json/${prefix} ${version})
License: ${info.license.title} (${info.license.spdx})${info.license.url ? ` — ${info.license.url}` : ''}
Author: ${info.author.name}${info.author.url ? ` — ${info.author.url}` : ''}
${copyright.notice}
Icons used: ${used.get(prefix).join(', ')}
${copyright.attribution ? 'Attribution required by the license: this notice.\n' : ''}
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
  `${ICONS.length} icons (${setEntries.length} sets) written to tech-icons.data.ts and THIRD_PARTY_NOTICES.txt\n`,
);
