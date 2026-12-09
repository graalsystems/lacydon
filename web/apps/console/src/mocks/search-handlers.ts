// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { db } from './db';

/**
 * `GET /search?q=` (`search`, ADR 0043) : le mock cherche dans ses projets et ses jobs (nom ou
 * description, casse ignorée, tous les mots exigés) et rend des `Result` du contrat — `result` est le
 * résumé que rend graal-api (`id`, `name`, `description`, `project_id`). Sans terme : 400
 * `MISSING_PARAMETER`, comme le backend. Le filtre par droit est celui du backend : le mock rend tout.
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
