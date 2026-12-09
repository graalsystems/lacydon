// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  firewallDefaults,
  firewallRuleFields,
  firewallRuleSchema,
  firewallValuesOf,
  ipCheckSchema,
  isAddress,
  isPortSpec,
  toFirewallRuleEditPayload,
  toFirewallRulePayload,
} from './firewall-forms';

describe('règle de pare-feu', () => {
  const schema = firewallRuleSchema(t);

  it('ports : un port, une liste, une plage croissante ou *', () => {
    for (const valid of ['443', '80,443', '8000-8080', '*', '1', '65535'])
      expect(isPortSpec(valid), valid).toBe(true);
    for (const invalid of ['0', '65536', '8080-8000', 'http', '443,', '1-1'])
      expect(isPortSpec(invalid), invalid).toBe(false);
  });

  it('côté externe : une adresse IPv4 ou un bloc CIDR', () => {
    for (const valid of ['203.0.113.7', '10.0.0.0/8', '81.250.12.0/24', '0.0.0.0/0'])
      expect(isAddress(valid), valid).toBe(true);
    for (const invalid of ['256.1.1.1', '10.0.0.0/33', 'console', '10.0.0'])
      expect(isAddress(invalid), invalid).toBe(false);
  });

  it('valeurs par défaut incomplètes : l’adresse est exigée, les autres erreurs sont nommées', () => {
    expect(issues(schema.safeParse(firewallDefaults()))).toEqual({ address: 'required' });
    expect(
      issues(schema.safeParse({ ...firewallDefaults(), address: 'partout', ports: '99999', platform: 'x' })),
    ).toEqual({
      address: 'admin.firewall.errors.address',
      ports: 'admin.firewall.errors.ports',
      platform: 'required',
    });
    expect(schema.safeParse({ ...firewallDefaults(), address: '203.0.113.0/24' }).success).toBe(true);
  });

  it('entrante : source = l’adresse, cible = la plateforme ; sortante : l’inverse', () => {
    const values = { ...firewallDefaults(), address: '203.0.113.0/24', description: ' Agence ' };
    expect(toFirewallRulePayload(values)).toEqual({
      type: 'ingress',
      protocol: 'tcp',
      ports: '443',
      source: '203.0.113.0/24',
      target: 'console',
      description: 'Agence',
    });
    expect(toFirewallRulePayload({ ...values, type: 'egress', platform: 'graal-run' })).toMatchObject({
      type: 'egress',
      source: 'graal-run',
      target: '203.0.113.0/24',
    });
  });

  it('les libellés suivent le sens ; un seul champ `address` et un seul `platform` visibles à la fois', () => {
    const fields = firewallRuleFields(t);
    const visible = (type: string) =>
      fields
        .filter((field) => !field.visibleWhen || field.visibleWhen({ type }))
        .map((field) => `${field.name}:${field.label}`);
    expect(visible('ingress')).toContain('address:admin.firewall.fields.source');
    expect(visible('egress')).toContain('address:admin.firewall.fields.egressTarget');
    expect(visible('egress').filter((entry) => entry.startsWith('address:'))).toHaveLength(1);
    expect(visible('egress').filter((entry) => entry.startsWith('platform:'))).toHaveLength(1);
  });

  it('édition : relit une règle sortante dans le bon sens, et n’émet que ce qui change', () => {
    const rule = {
      id: 'fw_export',
      type: 'egress',
      protocol: 'tcp',
      ports: '443',
      source: 'graal-run',
      target: '193.51.24.0/24',
      description: 'Export',
    };
    const values = firewallValuesOf(rule);
    expect(values).toMatchObject({ type: 'egress', address: '193.51.24.0/24', platform: 'graal-run' });
    expect(toJsonPatch(rule, toFirewallRuleEditPayload(rule, { ...values, ports: '443,8443' }))).toEqual([
      { op: 'replace', path: '/ports', value: '443,8443' },
    ]);
    expect(toJsonPatch(rule, toFirewallRuleEditPayload(rule, { ...values, description: '' }))).toEqual([
      { op: 'remove', path: '/description' },
    ]);
  });
});

describe('vérifier une adresse', () => {
  it('une adresse IPv4, pas un bloc', () => {
    const schema = ipCheckSchema(t);
    expect(schema.safeParse({ ip: '81.250.12.40' }).success).toBe(true);
    expect(issues(schema.safeParse({ ip: '81.250.12.0/24' }))).toEqual({ ip: 'admin.firewall.errors.ip' });
    expect(issues(schema.safeParse({ ip: '' }))).toEqual({ ip: 'required' });
  });
});
