# Contributing to Lacydon

Lacydon is the open-source (Apache 2.0) core of graal Data Platform. Contributions are welcome:
issues, documentation, fixes and features.

## Before you start

- **Security issues** never go into a public issue: see [`SECURITY.md`](SECURITY.md).
- Everyone taking part follows the [code of conduct](CODE_OF_CONDUCT.md). Issues start from a
  [form](https://github.com/graalsystems/lacydon/issues/new/choose): bug, feature request or question.
- For a change larger than a fix, open an issue first. A structuring decision gets an ADR in
  [`docs/adr/`](docs/adr/) (format and numbering: [`docs/adr/README.md`](docs/adr/README.md)).
- The project works in English: code, comments, log and error messages, tests, commit messages, the
  documentation in `docs/`, issues and pull requests. Two things are also translated into French: the
  public documentation (`docs/site/en/` and `docs/site/fr/`) and the texts of the console, through i18n.

## Developer Certificate of Origin

Every commit must be signed off: by adding a `Signed-off-by:` line you certify the
[Developer Certificate of Origin](DCO) — that you wrote the change, or have the right to submit it
under the project's license.

```sh
git commit -s
```

There is no CLA. What you contribute is licensed under Apache 2.0, the license of the project
(inbound = outbound).

## Set up

```sh
git config core.hooksPath .githooks   # gitleaks before every commit; never bypass it
```

| Part | Build and test |
| :-- | :-- |
| Backend (`backend/`, Spring Boot, Java 25) | `cd backend && ./mvnw -T1C verify` — run it from `backend/`, the wrapper looks for `.mvn/` in the current directory |
| Web (`web/`: console, MCP server, CLI) | `pnpm -C web install`, then `pnpm -C web -r typecheck`, `pnpm -C web -r lint`, `pnpm -C web -r test` |
| Helm charts (`deploy/`) | `./deploy/check-charts.sh` (helm lint, kubeconform against `deploy/schemas/`, admission rules) |
| Documentation | `docs/check-adr.sh` |
| The whole platform, locally, with Docker only | `dev/up.sh`, then `http://localhost:8090` (see [`INSTALL.md`](INSTALL.md) for a real cluster) |

## Rules a pull request must keep

1. **No secret in git.** Use `${VAR}` placeholders; real values live in your secret store or in a
   git-ignored `.env`.
2. **The REST contract is stable** (`backend/protocol/**/merged.yaml`): evolutions are additive, and a
   feature that is switched off answers **501 `feature_disabled`**, never 404. Regenerate the web
   client after a contract change.
3. **Charts in `deploy/`** create no Secret, Role, RoleBinding, NetworkPolicy, ResourceQuota or
   cluster-scoped object, and every pod meets the Kubernetes *restricted* Pod Security Standard
   (non-root, all capabilities dropped, seccomp `RuntimeDefault`).
4. **Console**: colours through the design tokens only, texts through i18n (French and English).
5. **Tests come with the change**: a backend change adds a test; a Kubernetes template change keeps
   `TemplateComplianceTest` and the golden files green (regenerate them with `GOLDEN_UPDATE=true` and
   read the diff).
