# Security policy

## Reporting a vulnerability

Write to **security@graal.systems** (French or English), or open a private security advisory on
GitHub. Please do not open a public issue: we would rather fix before we publish. The disclosure
policy is at <https://graal.systems/trust/disclosure> and `https://graal.systems/.well-known/security.txt`
(RFC 9116).

Include the version or commit, what you observed, how to reproduce it, and the impact you estimate.
We acknowledge within five working days, with a first assessment and a named contact. The
vulnerability is made public at most 90 days after the report, on a date agreed with you, and you are
credited in the security note if you wish. Research conducted in good faith and within this policy
will not be pursued. A vulnerability in an installation run by an organisation goes to that
organisation first (copy us if it lies in the software).

## Supported versions

Lacydon has no tagged release yet: only `main` receives security fixes, and there is no long-term
support branch. Upgrading is the fix.

## What we consider a vulnerability

- Any way for a user, a service account or an AI agent (MCP) to read or change data outside the
  projects and tenant it was granted.
- Any access to another tenant's data, secrets, runs or audit trail.
- Any secret leak: into a run, an image, a log, an API response or the console.
- Any way for a user workload (a run, a notebook, an endpoint) to escape its namespace, gain
  cluster privileges or reach the platform's own services beyond what its network policy allows.
- Any authentication or session bypass (OIDC, SAML, LDAP, Kerberos, API tokens).

## What we do not consider a vulnerability

- A finding that requires cluster-admin, or write access to the namespace where Lacydon runs.
- The local development stack (`dev/`), which uses fixed development credentials by design.
- Missing hardening that belongs to the host platform (disk encryption, DDoS protection, intrusion
  detection), as stated in `docs/site/en/security.md`.

## What we do, and where to check it

| Claim | Where to check it |
| :-- | :-- |
| Secrets never enter git: gitleaks runs before every commit | `.githooks/pre-commit`, `.gitleaks.toml` |
| A tenant's secrets are encrypted in the database | `docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md` |
| Every run gets its own NetworkPolicy | `docs/adr/0019-une-networkpolicy-par-run.md`, `RunNetworkPolicies.java` |
| Platform pods run non-root, with all capabilities dropped and the RuntimeDefault seccomp profile | `deploy/check-charts.sh`, `TemplateComplianceTest` |
| Images are signed with cosign | public key `deploy/cosign.pub` |
