// SPDX-License-Identifier: Apache-2.0
/**
 * Orval transformer applied to `contract/merged.yaml` (spike J1, see docs/design/spikes.md):
 *
 * 1. removes the `X-Tenant` header parameter from ALL operations — the mutator injects it
 *    from the URL's tenant, no caller passes it by hand;
 * 2. normalizes `style: simple` on query parameters: OpenAPI 3 only allows
 *    form / spaceDelimited / pipeDelimited / deepObject, the legacy contract writes `simple`
 *    (equivalent default on the Spring side: `form`, `explode: false` kept);
 * 3. normalizes the Java types leaked into the contract (`long`, `double`) to their
 *    OpenAPI equivalents (`integer/int64`, `number/double`).
 *
 * The counters go to stderr: they feed the spike report.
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

  // Full traversal of the document: Java types can appear anywhere (parameters, schemas).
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
    `[transformer] X-Tenant removed: ${removedTenant} · query styles normalized: ${fixedStyle} · Java types fixed: ${fixedType}\n`,
  );
  return spec;
};
