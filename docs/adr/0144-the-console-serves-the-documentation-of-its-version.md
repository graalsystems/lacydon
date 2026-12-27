# ADR 0144 — The console serves the documentation of its own version, for the assistants that read it

**Date**: 2026-12-27 · **Status**: accepted (Vincent's decision of 2026-12-27: the documentation an assistant reads
is provided by graalsystems to every organisation, and is that of the release deployed) · **Scope**:
`web/apps/console` (`documentation.ts`, nginx) · **Completes**: ADR 0124.

## Context

People ask an assistant how to do something in the platform. The documentation is on graal.systems (ADR 0124), which
follows the latest release: it may describe a screen the installed version does not have, and a closed network does
not reach it. A copy kept by each organisation, in a knowledge base for instance, has to be kept in step by hand.

## Decision

1. **The build of the console writes `documentation.json`**, served at `/documentation.json` without signing in: the
   pages of `docs/site/en` as written, their public address, and the French names of the screens and buttons the pages
   put in bold, taken from the console's own texts. The content is public already.
2. **The format is not tied to a reader**: `product-documentation/1` (`title`, `language`, `url`, `revision`, `pages`,
   `names`). `revision` is a digest of the pages: a reader knows whether something changed.
3. **English only**: a model reads the English pages and answers in the language of the question. A second copy
   would double what is searched and give each page twice.
4. **People still read graal.systems**: this is a file for programs. ADR 0124 stands.

## Consequences

- What an assistant reads changes with the image of the console, and only then. A correction of the documentation
  alone reaches it with the next image.
- The build reads `docs/site/en`, outside `web/`: a partial clone must bring it. `documentation.test.ts` fails without
  it. The local image (`dev/app/console.Dockerfile`) only has `web/`: it says so when it is built and answers 404.
- About 320 KB in the image, sent compressed, only to who asks for the file.

## Rejected

- **A documentation tool in the MCP server**: it needs an account and one connection per organisation, for public
  pages.
- **Reading graal.systems**: the latest release, not the one installed.

## Proof

`web/apps/console/documentation.test.ts`: the pages are those of the folder, as written; the revision follows the text;
the build writes the file, and leaves it out when there is no folder; the names come from the console's texts. The
image was built and asked for the file.
