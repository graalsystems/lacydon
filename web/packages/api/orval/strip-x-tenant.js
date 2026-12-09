// SPDX-License-Identifier: Apache-2.0
/**
 * Transformer orval appliqué à `contract/merged.yaml` (spike J1, cf. docs/design/spikes.md) :
 *
 * 1. retire le paramètre d'en-tête `X-Tenant` de TOUTES les opérations — le mutator l'injecte
 *    depuis le tenant de l'URL, aucun appelant ne le passe à la main ;
 * 2. normalise `style: simple` sur les paramètres de query : OpenAPI 3 n'autorise que
 *    form / spaceDelimited / pipeDelimited / deepObject, le contrat legacy écrit `simple`
 *    (défaut équivalent côté Spring : `form`, `explode: false` conservé) ;
 * 3. normalise les types Java fuités dans le contrat (`long`, `double`) vers leurs
 *    équivalents OpenAPI (`integer/int64`, `number/double`).
 *
 * Les compteurs partent sur stderr : ils alimentent le rapport du spike.
 */
const METHODS = ['get', 'put', 'post', 'delete', 'options', 'head', 'patch', 'trace'];
const QUERY_STYLES = new Set(['form', 'spaceDelimited', 'pipeDelimited', 'deepObject']);
const JAVA_TYPES = {
  long: { type: 'integer', format: 'int64' },
  int: { type: 'integer', format: 'int32' },
  double: { type: 'number', format: 'double' },
  float: { type: 'number', format: 'float' },
};

export default (spec) => {
  let removedTenant = 0;
  let fixedStyle = 0;
  let fixedType = 0;

  // Parcours complet du document : les types Java peuvent apparaître partout (paramètres, schémas).
  const normalizeTypes = (node) => {
    if (Array.isArray(node)) return node.forEach(normalizeTypes);
    if (!node || typeof node !== 'object') return;
    const mapped = typeof node.type === 'string' ? JAVA_TYPES[node.type] : undefined;
    if (mapped) {
      node.type = mapped.type;
      node.format ??= mapped.format;
      fixedType += 1;
    }
    for (const value of Object.values(node)) normalizeTypes(value);
  };

  const isTenant = (parameter) =>
    parameter && parameter.in === 'header' && String(parameter.name).toLowerCase() === 'x-tenant';

  const clean = (holder) => {
    if (!Array.isArray(holder?.parameters)) return;
    const before = holder.parameters.length;
    holder.parameters = holder.parameters.filter((parameter) => !isTenant(parameter));
    removedTenant += before - holder.parameters.length;
    for (const parameter of holder.parameters) {
      if (parameter?.in === 'query' && parameter.style && !QUERY_STYLES.has(parameter.style)) {
        parameter.style = 'form';
        fixedStyle += 1;
      }
    }
  };

  for (const item of Object.values(spec.paths ?? {})) {
    clean(item);
    for (const method of METHODS) clean(item[method]);
  }
  normalizeTypes(spec);

  process.stderr.write(
    `[transformer] X-Tenant retirés : ${removedTenant} · styles de query normalisés : ${fixedStyle} · types Java corrigés : ${fixedType}\n`,
  );
  return spec;
};
