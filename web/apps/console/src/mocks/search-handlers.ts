// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { db } from './db';

/**
 * `GET /search?q=` (`search`, ADR 0043): the mock searches its projects and jobs (name or
 * description, case ignored, all words required) and returns contract `Result`s — `result` is the
 * summary that graal-api returns (`id`, `name`, `description`, `project_id`). Without a term: 400
 * `MISSING_PARAMETER`, like the backend. The filter by permission is the backend's: the mock returns everything.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

export function searchHandlers() {
  return [
    http.get(route('/search'), ({ request }) => {
      const q = (new URL(request.url).searchParams.get('q') ?? '').trim().toLowerCase();
      if (!q) {
        return HttpResponse.json(
          { code: 'MISSING_PARAMETER', message: 'Parameter q is mandatory' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const words = q.split(/\s+/u);
      const hit = (...texts: (string | undefined)[]) => {
        const haystack = texts.filter(Boolean).join(' ').toLowerCase();
        return words.every((word) => haystack.includes(word));
      };
      const projects = db.projects().filter((project) => hit(project.name, project.description));
      const jobs = db
        .projects()
        .flatMap((project) => (project.id ? db.jobs(project.id) : []))
        .filter((job) => hit(job.name));
      const results = [
        ...projects.map((project) => ({
          type: 'project',
          result: {
            id: project.id,
            name: project.name,
            ...(project.description ? { description: project.description } : {}),
            ...(project.updated ? { updated: project.updated } : {}),
          },
        })),
        ...jobs.map((job) => ({
          type: 'job',
          result: {
            id: job.id,
            name: job.name,
            project_id: job.project_id,
            ...(job.updated ? { updated: job.updated } : {}),
          },
        })),
      ].slice(0, 50);
      return HttpResponse.json(results, { headers: MEDIA('result') });
    }),
  ];
}
