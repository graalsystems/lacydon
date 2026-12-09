// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { notificationKey, toAgentConnections, toAgentEvents, toAppNotifications } from './live-agents';

const NOW = new Date('2026-09-25T20:00:00Z');
const agentNotification = {
  icon: 'agent',
  to: 'usr_1',
  subject: 'agent-mcp a lancé job_conso_temp',
  body: 'run #12 · via MCP',
  vars: { actor: 'agent-mcp', tool: 'run_job', at: '2026-09-25T19:58:00Z', kind: 'agent' },
};

describe('toAppNotifications', () => {
  it('lit la forme interne du backend et allume le badge tant que la notification n’a pas été vue', () => {
    const [first] = toAppNotifications([agentNotification], new Set(), NOW);
    expect(first?.kind).toBe('agent');
    expect(first?.title).toBe(agentNotification.subject);
    expect(first?.at).toBe('2026-09-25T19:58:00Z');
    expect(first?.unread).toBe(true);
    const [seen] = toAppNotifications(
      [agentNotification],
      new Set([notificationKey(agentNotification)]),
      NOW,
    );
    expect(seen?.unread).toBe(false);
  });

  it('reconnaît une notification du serveur MCP à sa signature `actor_kind`, quel que soit son icône', () => {
    const [fromMcp] = toAppNotifications(
      [
        {
          icon: 'success',
          to: 'usr_1',
          subject: 'agent-mcp a lancé job_conso_temp',
          body: 'via MCP',
          vars: { actor: 'agent-mcp', actor_kind: 'agent', channel: 'mcp', tool: 'run_job' },
        },
      ],
      new Set(),
      NOW,
    );
    expect(fromMcp?.kind).toBe('agent');
    const [human] = toAppNotifications(
      [{ icon: 'success', subject: 'run terminé', body: '', vars: {} }],
      new Set(),
      NOW,
    );
    expect(human?.kind).toBe('success');
  });

  it('affiche la plus récente en premier (le backend garde l’ordre d’arrivée)', () => {
    const items = toAppNotifications(
      [
        { subject: 'ancienne', body: '', vars: {} },
        { subject: 'récente', body: '', vars: {} },
      ],
      new Set(),
      NOW,
    );
    expect(items.map((item) => item.title)).toEqual(['récente', 'ancienne']);
    // Sans `vars.at`, la date est celle de la première observation — jamais « Invalid Date ».
    expect(Number.isNaN(Date.parse(items[0]?.at ?? ''))).toBe(false);
  });

  it('ne lit pas un icon inconnu comme un échec', () => {
    const [item] = toAppNotifications([{ icon: 'info', subject: 'x', body: 'y' }], new Set(), NOW);
    expect(item?.kind).toBe('success');
  });
});

describe('toAgentConnections / toAgentEvents', () => {
  it('marque en ligne une identité qui a agi il y a moins de 15 minutes', () => {
    const [agent] = toAgentConnections(
      [{ id: 'idn_1234abcd', name: 'agent-mcp', type: 'internal', created: '2026-09-20T00:00:00Z' }],
      [agentNotification],
      NOW,
    );
    expect(agent?.online).toBe(true);
    expect(agent?.lastSeenAt).toBe('2026-09-25T19:58:00Z');
    expect(agent?.tokenHint).toBe('idn_…abcd');
  });

  it('ne garde dans le flux que les outils MCP connus', () => {
    const events = toAgentEvents(
      [
        agentNotification,
        { icon: 'agent', subject: 'x', body: '', vars: { actor: 'agent-mcp', tool: 'inconnu' } },
      ],
      NOW,
    );
    expect(events).toHaveLength(1);
    expect(events[0]?.tool).toBe('run_job');
    expect(events[0]?.agent).toBe('agent-mcp');
  });
});
