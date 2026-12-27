# Public documentation of graal Data Platform

This folder is the **source** of the public documentation of graal Data Platform, published at
<https://graal.systems/docs/data-platform> (and `/en/docs/data-platform`). It is published nowhere
else ([ADR 0124](../adr/0124-the-public-docs-live-in-the-product-repository.md)).

## How it reaches graal.systems

The `docs-sync` robot of the website repository (`graalsystems/website`,
`.github/workflows/docs-sync.yml`) checks this folder every hour: as long as the Data Platform has no
release (tag `vX.Y.Z`), it follows the `main` branch; after that, it will follow the tag of the
latest release. When this folder has changed, it copies it, checks the site (FR/EN parity, build,
links) and opens a PR on the site. **A fix is made here**, never in the website repository.

The build of the console also puts the English pages in its image, as `/documentation.json`: that is what an
assistant reads to answer for the version installed
([ADR 0144](../adr/0144-the-console-serves-the-documentation-of-its-version.md)).

## What this folder contains

| Path | Role |
|---|---|
| `fr/<page>.md` | A page in French, in Starlight format (front matter `title`, `description`) |
| `en/<page>.md` | The **same** page in English, **same file name** (the site address depends on it) |
| `sidebar.json` | The sidebar: groups and pages in order, FR and EN labels |

Rules, checked by the robot before any PR:
- every page exists in both languages, under the same name;
- every page of `sidebar.json` exists, except those marked `"site": true` (`editions`, `examples`:
  graal's offering, written by the site);
- a file name does not change: it makes the public address (`/docs/data-platform/<page>`).

To add a page: the `.md` in `fr/`, its mirror in `en/`, and its entry in `sidebar.json`.
The writing rules of the site apply (no unsourced market claim, no forbidden name): see the
`CLAUDE.md` of the website repository.
