# ADR 0130 — Add-on modules live next to the platform, never inside it

**Date**: 2026-12-24 · **Status**: proposed · **Scope**: `backend/app` (`core/extension`, `app/extension`,
`app/liquibase`), contract (`GET /modules`), chart (`api.modules.removed`).

## Context

Some features only make sense for part of the installations, or are written by somebody else: a policy that
hides columns, an export of the audit log to a given tool, a connector to an in-house directory. Until now the
only way to add one was to change the platform — or to maintain a fork, which stops following it after a few
releases.

Three facts of the code decided the shape:

- `graal-api` scans only its own packages (`scanBasePackages = "graal.systems.app"`) and imports its
  configurations by name. It already lets Spring Boot load the auto-configurations found on the classpath: a jar
  that carries `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` is loaded
  without a line of code in the platform.
- WebFlux composes every `RouterFunction` bean of the context, and the security chain comes before all of them:
  a route added by a jar is authenticated like the others.
- The migrations, on the other hand, were a closed list (`GraalMigrations.MIGRATIONS`): a module had no way to
  bring its own tables.

## Decision

1. **A module is a jar on the classpath of `graal-api`**, loaded by Spring Boot's auto-configuration. It
   declares one bean of type `graal.systems.core.extension.PlatformModule`: identifier, name, version, features,
   migrations. The platform names no module, and works without any.
2. **It adds, it does not replace.** The extension points are the types of `graal.systems.core.extension`, and
   nothing else is promised. The platform asks for them where it needs them; without a module, nothing changes.
   An extension point is only added with its first caller.
3. **The version of the extension points is compared at startup** (`extensionApi()`, a constant copied into the
   module when it is compiled). A module built for another version is refused, with the version it expects.
4. **Its tables are its own.** A module brings changelogs under `db/changelog/`, played after those of the
   platform, under the same lock, in a schema that belongs to it. A schema of the platform is refused: the
   platform must be able to evolve its tables without knowing the modules. These changelogs count in the
   fingerprint that lets Liquibase be skipped.
5. **Its routes live under `/api/v1/modules/<id>/`**, outside the contract of the platform. Without the module
   they do not exist (404, not 501: the contract never promised them).
6. **`GET /modules`** lists the installed modules and their features, for any signed-in caller: the console uses
   it to show or hide pages. It carries nothing of a tenant.
7. **A module that guards data cannot disappear silently.** A module may declare that it restricts access to
   data (`guardsData()`). The database remembers it (`s_system.platform_module`); if a later startup does not
   find it, `graal-api` refuses to start. Otherwise the wrong image, deployed by mistake, would lift the
   restrictions without a word: every query would just return more. The operator who really removes the module
   names it in `graal.modules.removed` for one rollout. A module that is installed and still named there is also
   refused, so that a leftover of that setting does not switch the check off.
8. **The data of a module goes with the organization.** The identifiers of organizations are reused: a row left
   behind would be inherited by the next one of the same name. A module that keeps rows per organization declares a
   `TenantDataOwner`, called when an organization is deleted, after the platform erased its own data.
9. **The secrets of a module follow the root key.** A module seals its secrets with `TenantSecretStore` and keeps
   them in its own tables, which the rotation of the root (ADR 0039) cannot know. It declares a `SealedValueOwner`,
   and the rotation takes its values over. A module that fails to hand them over keeps the rotation incomplete:
   the operator must not be told that the old root can go.

## Rejected

- **A plugin directory scanned at run time, with its own class loader.** It buys the installation of a module
  without building an image, and costs a second dependency resolution, a class loader leak at each reload, and
  code that no image scan sees. An installation already deploys images by digest: a module is a layer.
- **Feature flags for modules inside the platform.** The code of the module would live here, with its
  dependencies and its vulnerabilities, for everyone.
- **Webhooks only.** Enough for notifications. Not for a decision that must be taken before a query runs.
- **Module interfaces for everything, in advance.** Each one is a promise to keep. They come with a caller.

## Consequences

- An image with modules is built from that of the platform by adding jars. The entry point becomes
  `java -cp /app/graal-api.jar:/app/modules/* graal.systems.app.GraalApplication` (`-jar` ignores `-cp`), and the
  AOT cache must be trained again: it is only valid for the classpath it was trained with (ADR 0103).
- The jar of a module must contain its directory entries (Maven and Gradle write them): without them Spring does
  not see its changelogs in the fingerprint, and `graal-api` refuses to start rather than skip them.
- A module runs inside `graal-api`, with its rights: installing one is an operator's decision, of the same weight
  as choosing the image.
- The pages of a module in the console are not covered by this record.

## Proof

`AddOnModuleContextTest`: a jar the platform does not know (its auto-configuration, its changelog, its route),
put on the classpath of the real `graal-api`; its tables, its route and its line in `GET /modules` are there, all
of it refused without a token; then the same database without the jar, and the startup refused.
`ModuleRegistryTest` and `ModulePresenceTest` hold the refusals one by one.
