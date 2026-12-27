// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  consolePath,
  notificationKey,
  toAgentConnections,
  toAgentEvents,
  toAppNotifications,
} from './live-agents';

const NOW = new Date('2026-09-25T20:00:00Z');
const agentNotification = {
  icon: 'agent',
  to: 'usr_1',
  subject: 'agent-mcp a lancé job_conso_temp',
  body: 'run #12 · via MCP',
  vars: { actor: 'agent-mcp', tool: 'run_job', at: '2026-09-25T19:58:00Z', kind: 'agent' },
};

describe('toAppNotifications', () => {
  it('reads the backend’s internal form and lights the badge until the notification is seen', () => {
    const [first] = toAppNotifications([agentNotification], NOW);
    expect(first?.kind).toBe('agent');
    expect(first?.title).toBe(agentNotification.subject);
    expect(first?.at).toBe('2026-09-25T19:58:00Z');
    expect(first?.unread).toBe(true);
    const [seen] = toAppNotifications([{ ...agentNotification, id: 7 }], NOW, 7);
    expect(seen?.unread).toBe(false);
  });

  it('recognizes an MCP server notification by its `actor_kind` signature, whatever its icon', () => {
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
      NOW,
    );
    expect(fromMcp?.kind).toBe('agent');
    const [human] = toAppNotifications(
      [{ icon: 'success', subject: 'run terminé', body: '', vars: {} }],
      NOW,
    );
    expect(human?.kind).toBe('success');
  });

  it('shows the most recent first (the backend keeps arrival order)', () => {
    const items = toAppNotifications(
      [
        { subject: 'old', body: '', vars: {} },
        { subject: 'recent', body: '', vars: {} },
      ],
      NOW,
    );
    expect(items.map((item) => item.title)).toEqual(['recent', 'old']);
    // Without `vars.at`, the date is that of the first observation — never "Invalid Date".
    expect(Number.isNaN(Date.parse(items[0]?.at ?? ''))).toBe(false);
  });

  it('takes the sender from the server alone, and never drops one that has no name', () => {
    const senderOf = (sender?: { type: string; id: string; name: string }) =>
      toAppNotifications(
        [{ subject: 's', vars: { sender: 'graal', actor: 'x' }, ...(sender ? { sender } : {}) }],
        NOW,
      )[0]?.sender;
    expect(senderOf({ type: 'user', id: 'u1', name: 'alice' })).toEqual({
      name: 'alice',
      application: false,
    });
    expect(senderOf({ type: 'client', id: 'c1', name: '' })).toEqual({ name: 'c1', application: true });
    expect(senderOf({ type: 'client', id: '', name: '' })).toEqual({ name: '?', application: true });
    expect(senderOf()).toBeUndefined();
  });

  it.each([
    ['failed', 'failure'],
    ['error', 'failure'],
    ['success', 'success'],
    ['info', 'info'],
    ['plug', 'info'],
    [undefined, 'info'],
  ])('icon %s: %s', (icon, kind) => {
    const [item] = toAppNotifications([{ ...(icon ? { icon } : {}), subject: 'x', body: 'y' }], NOW);
    expect(item?.kind).toBe(kind);
  });
});

describe('toAgentConnections / toAgentEvents', () => {
  it('marks as online an identity that acted less than 15 minutes ago', () => {
    const [agent] = toAgentConnections(
      [{ id: 'idn_1234abcd', name: 'agent-mcp', type: 'internal', created: '2026-09-20T00:00:00Z' }],
      [agentNotification],
      NOW,
    );
    expect(agent?.online).toBe(true);
    expect(agent?.lastSeenAt).toBe('2026-09-25T19:58:00Z');
    expect(agent?.tokenHint).toBe('idn_…abcd');
  });

  it('keeps in the feed only the known MCP tools', () => {
    const events = toAgentEvents(
      [
        agentNotification,
        { icon: 'agent', subject: 'x', body: '', vars: { actor: 'agent-mcp', tool: 'unknown' } },
      ],
      NOW,
    );
    expect(events).toHaveLength(1);
    expect(events[0]?.tool).toBe('run_job');
    expect(events[0]?.agent).toBe('agent-mcp');
  });
});

describe('time and link of a notification', () => {
  it('shows when the server wrote it, before what the sender said', () => {
    const [item] = toAppNotifications([{ ...agentNotification, created: '2026-09-22T08:00:00Z' }], NOW);
    expect(item?.at).toBe('2026-09-22T08:00:00Z');
  });

  it('keeps apart two identical messages written at different times', () => {
    const message = { subject: 'Job failed!', body: 'same' };
    expect(notificationKey({ ...message, created: '2026-09-22T08:00:00Z' })).not.toBe(
      notificationKey({ ...message, created: '2026-09-22T09:00:00Z' }),
    );
  });

  it('follows a path of the console', () => {
    for (const link of ['/jobs/j/runs/r', '/projects/p/jobs/j/runs/r?tab=logs#end']) {
      expect(consolePath(link)).toBe(link);
    }
    expect(consolePath(`/${'a'.repeat(499)}`)).toHaveLength(500);
  });

  it('refuses a link that could leave the console', () => {
    for (const link of [
      '//evil.example',
      '/\\evil',
      'javascript:alert(1)',
      'https://evil.example/x',
      'jobs/j',
      '',
      '/jobs\n/x',
      '/\t/evil.example',
      '/..',
      '/jobs/../../other',
      '/%2E%2e/other',
      `/${'a'.repeat(500)}`,
      42,
    ]) {
      expect(consolePath(link), String(link)).toBeUndefined();
    }
    const [item] = toAppNotifications([{ subject: 's', link: '//evil.example' }], NOW);
    expect(item?.link).toBeUndefined();
  });
});

describe('identity of a row', () => {
  const full = Array.from({ length: 3 }, (_, index) => ({
    ...agentNotification,
    id: 40 + index,
    subject: `run ${index}`,
  }));
  const next = [...full.slice(1), { ...agentNotification, id: 43, subject: 'run 3' }];

  it('is the id of the server, which stays when the oldest row leaves a full inbox', () => {
    expect(toAppNotifications(full, NOW).map((item) => item.id)).toEqual(['42', '41', '40']);
    expect(toAppNotifications(next, NOW).map((item) => item.id)).toEqual(['43', '42', '41']);
    expect(toAgentEvents(next, NOW).map((item) => item.id)).toEqual(['43', '42', '41']);
  });

  it('shows the rows of an API that gives no id, unread and each under its own key', () => {
    const items = toAppNotifications([agentNotification, agentNotification], NOW, 1_000);
    expect(items.map((item) => item.unread)).toEqual([true, true]);
    expect(new Set(items.map((item) => item.id)).size).toBe(2);
    expect(items[1]?.id).toBe(`0:${notificationKey(agentNotification)}`);
  });

  it('names the organization it was written in', () => {
    const [item] = toAppNotifications([{ subject: 's', tenant_id: 'other' }], NOW);
    expect(item?.tenantId).toBe('other');
  });
});
