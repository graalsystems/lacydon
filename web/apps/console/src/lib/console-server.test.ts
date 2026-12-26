// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import server from '../../docker/templates/http-default.conf.template?raw';

/** nginx decides what the image answers, and it does not run here: its two patterns are read, then applied. */
describe('the web server of the console', () => {
  const unavailable = new RegExp(/location ~ (\S+) \{[^}]*return 503 /.exec(server)?.[1] ?? 'none');
  const retryAfter = new RegExp(/~(\S+)\s+"5";/.exec(server)?.[1] ?? 'none');

  // The addresses that the ingress of the chart gives to graal-api and to the edge broker.
  it.each(['/api/v1/me', '/mlflow/acme/sales/api', '/push', '/mqtt'])(
    '%s that nobody serves is a 503 to try again, never the page of the console',
    (path) => {
      expect(path).toMatch(unavailable);
      expect(path).toMatch(retryAfter);
    },
  );

  it.each(['/', '/acme/projects', '/apiary/jobs', '/pushkin/jobs', '/mlflowers'])(
    '%s is the console',
    (path) => {
      expect(path).not.toMatch(unavailable);
      expect(path).not.toMatch(retryAfter);
    },
  );
});
