# Add-on modules in the console

A server module (`docs/adr/0130-add-on-modules-next-to-the-platform.md`) brings routes under
`/api/v1/modules/<id>/`. Its screens are added to the console **when the console is built**:

```sh
GRAAL_CONSOLE_MODULES=/abs/path/to/installed.ts pnpm -C web/apps/console build
GRAAL_CONSOLE_MODULES=/abs/path/to/installed.ts pnpm -C web/apps/console typecheck:modules
```

The variable names a file that replaces [`installed.ts`](installed.ts). It exports
`installedModules: readonly ConsoleModule[]` ([`types.ts`](types.ts)). `vite dev` reads it too, and
Vitest then runs the tests found in the folder of that file, not those of the console. Without it, the
console is the ordinary one and never calls `GET /modules`.

A complete sample: [`e2e/fixtures/console-module`](../../e2e/fixtures/console-module)
(`pnpm -C web/apps/console e2e:modules`).

## What a module gets

- **Pages** at `/<tenant>/modules/<id>/<path>`, with the rest of the URL in the `path` prop. Each has an
  entry in its group of the sidebar and in the ⌘K palette.
- **Tabs** on a catalog table, after those of the console, with the table and its path.
- **Texts**: `locales.fr` and `locales.en`, read with `useModuleTranslation('<id>')` (`@/modules/i18n`).

An entry, a page or a tab exists only if `GET /modules` lists the module and its `feature`. A
`permission` hides the entry and refuses the page, or removes the tab: the module's routes must still
check it on the server, the console protects nothing.

## What may be imported

Stable for modules:

| Import                                                                                      | For                                            |
| ------------------------------------------------------------------------------------------- | ---------------------------------------------- |
| `@/modules/types`, `@/modules/i18n`                                                         | the declaration and the texts                  |
| `@/components/patterns`                                                                     | page header, list, detail, form, states, `Can` |
| `@/components/ui/*`                                                                         | the primitives                                 |
| `@/lib/format`                                                                              | numbers, dates, sizes                          |
| `@graal/api` (`apiRequest`, `apiFetch`, `ApiError`)                                         | calls, with the tenant and the token set       |
| `react`, `react-i18next`, `@tanstack/react-query`, `@tanstack/react-router`, `lucide-react` | the console's own copies                       |

Anything else under `@/` can be imported, and may change in any commit. The type check of the build is
what says so: a module's console is built from the console's sources at one commit.

Query keys start with the tenant (`[tenantId, 'module-<id>', …]`): two tenants never share a cache.

## Where the module lives

Anywhere; the path must be absolute. The packages of the table above are resolved from the console
(`SHARED_PACKAGES` in `modules.config.ts`), and for its tests `vitest`, `msw` and
`@testing-library/react`. A module that needs another package keeps its own
`node_modules` next to its files. The folder of the file is added to Tailwind's sources.
