// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';
import { dataDb } from './data-db';

/**
 * The mock's `POST /assist/tables/describe`: the table is looked up in the mock catalog (name or
 * id at each level, like the backend), the description is drawn from its fields, the profile
 * from a fictitious sample. `apply: true` writes it to the catalog with the mark
 * `graal.ai.description = generated` (+ `.model`, `.at`), like `AssistantManager#describeTable`.
 */
export function describeTableMock(input: Record<string, unknown>) {
  const error = (status: number, code: string, message: string) =>
    HttpResponse.json(
      { code, message },
      { status, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
    );
  const layer = dataDb.layer(String(input['layer_id'] ?? ''));
  const database = layer ? dataDb.database(layer, String(input['database_id'] ?? '')) : undefined;
  const table = database ? dataDb.table(database, String(input['table'] ?? '')) : undefined;
  if (!table) return error(404, 'TABLE_NOT_FOUND', 'Table does not exist');
  const fields = dataDb.fields(table);
  const rows = typeof input['sample_rows'] === 'number' ? input['sample_rows'] : 50;
  const description =
    `Table ${table.name} (${table.layer} layer, database ${table.database}) contains one row per region per day; ` +
    `it has ${fields.length} column(s).\n` +
    fields
      .map(
        (field) =>
          `- ${field.technical_name} (${field.type}): ${field.description ?? 'value observed in the sample'}.`,
      )
      .join('\n');
  const profile = fields.map((field, index) => ({
    column: field.technical_name,
    type: field.type,
    nulls: index === 0 ? 0 : index,
    distinct: 4 + index * 3,
    min: field.type === 'string' ? 'Grand Est' : '0',
    max: field.type === 'string' ? 'Occitanie' : String(9_000 + index),
  }));
  const apply = input['apply'] === true;
  if (apply) {
    dataDb.patch(table, [
      { op: 'replace', path: '/description', value: description },
      {
        op: 'add',
        path: '/metadata',
        value: {
          'graal.ai.description': 'generated',
          'graal.ai.description.model': 'mistral-small',
          'graal.ai.description.at': new Date().toISOString(),
        },
      },
    ]);
  }
  return HttpResponse.json(
    {
      table_id: table.id,
      table: table.name,
      description,
      status: apply ? 'applied' : 'generated',
      profile,
      sample_rows: Math.min(rows, 50),
      sample_error: null,
      model: 'mistral-small',
    },
    { headers: { 'Content-Type': 'application/json' } },
  );
}
