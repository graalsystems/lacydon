// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { destinationText, egressSearchText } from './egress-model';

describe('outbound flows of connections', () => {
  it('a destination reads as the NetworkPolicy opens it', () => {
    expect(destinationText({ kind: 'host', host: 'pg-conso.energie-demo.internal', port: 5432 })).toBe(
      'pg-conso.energie-demo.internal:5432',
    );
    expect(destinationText({ kind: 'cluster', namespace: 'graal-warehouses', port: 5432 })).toBe(
      'graal-warehouses:5432',
    );
    expect(destinationText({ kind: 'fqdn', host: 'odre.opendatasoft.com', port: 443 })).toBe(
      'odre.opendatasoft.com:443',
    );
    expect(destinationText({ kind: 'pinned', host: 'api.example.fr', port: 443, address: '10.0.0.4' })).toBe(
      'api.example.fr:443 → 10.0.0.4',
    );
  });

  it('the search covers the connection, its destinations and its jobs', () => {
    const text = egressSearchText({
      connection_name: 'api-odre',
      connection_type: 'http',
      destinations: [{ kind: 'fqdn', host: 'odre.opendatasoft.com', port: 443 }],
      jobs: [{ job_id: 'job_4b91', job_name: 'consolidation' }],
    });
    expect(text).toContain('api-odre');
    expect(text).toContain('odre.opendatasoft.com:443');
    expect(text).toContain('consolidation');
  });
});
