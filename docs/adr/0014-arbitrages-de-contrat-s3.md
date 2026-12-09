# ADR 0014 — Les cinq arbitrages de contrat du S3

**Date** : 2026-09-25 · **Statut** : acceptée · **Portée** : `backend/protocol/`,
`backend/` (implémentation), conséquences pour `web/apps/console` et `web/apps/mcp`

## Contexte

Quatre chantiers différents — patterns front, serveur MCP — ont buté sur le même
mur : le contrat `merged.yaml` dit une chose, l'implémentation en dit une autre,
et personne n'avait autorité pour trancher. Un cinquième point, plus dangereux,
n'avait été vu par personne parce qu'il est **invisible sur mocks**.

La règle 2 de `CLAUDE.md` autorise les évolutions **additives** du contrat. Les
cinq points ci-dessous ont été tranchés en regardant **ce que le handler fait
réellement**, pas ce que le YAML annonce.

Le contrat reste stable : **198 chemins, 342 opérations, 263 schémas** dans
`merged.yaml`, avant comme après. `common-v100.yaml` passe de 19 à 20 schémas
(ajout de `FieldError`). Contrôle rejouable :
`graal.systems.app.contract.ContractStabilityTest`.

## 1. `Error` n'avait pas de niveau champ

**Constat.** `Error` portait `code`, `message`, `reason`, `hint`. Aucune réponse
ne pouvait dire *quel champ* d'un formulaire était fautif. La console a donc
inventé sa propre convention : un `mapServerError` par écran
(`web/apps/console/src/components/patterns/resource-form.tsx`), qui devine le
champ à partir du texte du message.

**Décision.** Addition d'un tableau optionnel `errors: FieldError[]`, où
`FieldError = { field, code, message }`. `field` est un **JSON Pointer**
(RFC 6901) relatif au corps de la requête (`/name`,
`/options/instanceType`) ou le nom nu du paramètre pour un paramètre de requête
ou de chemin (`resource_id`).

**Rétro-compatibilité.** Le champ est `NON_EMPTY` : une erreur globale sort
**octet pour octet** comme avant. Vérifié par un test sur le mapper réel.

**Côté implémentation.** `SharedErrorCodes.MISSING_PARAMETER` et
`WRONG_TYPE_PARAMETER` le remplissent seuls — leur premier argument *est* le nom
du champ. Les `StandardErrorCodes` par service peuvent suivre au fil du portage :
`Error.withFieldError(String)` est le raccourci.

## 2. `GET /projects` : c'est le **contrat** qui a raison

**Constat.** Le contrat déclare un tableau ; `apps/console/src/mocks/handlers.ts`
rend une page Spring, avec des paramètres de pagination que le contrat ne déclare
même pas. L'un des deux est faux.

**Décision — le mock est faux.** `ProjectHandler#findProjects` fait
`collectList()` puis `bodyValue(List<Project>)` : un tableau nu. Il n'y a ni
`Pageable`, ni `PageImpl`, ni paramètre `page`/`size` sur cette route. C'est
d'ailleurs l'exception : `findJobsByProjectId` **est** paginé et le contrat le
dit (`PageUtils.getPageable(request)`).

**Ce que le front doit faire.** Aligner le handler MSW sur un tableau. Preuve
côté backend : `ProjectHandlerTests#findProjects_json` attend déjà un tableau JSON
et il est vert.

**Réserve.** `createProject` répond **201 Created** (avec un `Location`) alors que
le contrat annonce 200. Non corrigé ici — c'est une seconde addition, à faire avec
la régénération du client. Signalé pour ne pas être découvert écran par écran.

## 3. `Graph` expose `compatible_framework`

**Constat.** Le legacy déduisait les modes d'exécution possibles d'un graphe de
`metadata.compatible_framework` — une map `framework -> booléen` que l'éditeur
posait à partir de la réponse du service low-code
(`FrameworkVisitor.frameworks_list`). Rien ne le déclarait dans le contrat, donc
la console a figé `['pyspark', 'pandas']` faute de mieux
(`web/apps/console/src/features/jobs/job-types.ts`).

**Décision.** Addition d'un `compatible_framework: string[]` **dérivé**, pas d'un
nouveau stockage. La source de vérité reste `metadata`, seule colonne persistée
(`R2dbcGraphRepositoryAdapterImpl`) :

- le getter le dérive de `metadata` quand le champ n'a pas été posé ;
- **les deux formes historiques se lisent** : la map du legacy
  `{"pyspark": true, "flink": false}` (on ne garde que les vrais, comme
  `job-new.component.ts`) et la liste du low-code `["pyspark", "pandas"]` ;
- le setter le réécrit dans `metadata`, donc un aller-retour par l'API le
  conserve ;
- absent quand la clé n'existe pas — **pas** un tableau vide, qui ferait croire
  « aucun mode possible ».

## 4. `Notification1.vars` : c'est le contrat qui était faux

**Constat.** Déclaré `type: string` **tout en portant** `additionalProperties` —
incohérent, et c'est le `type` que les générateurs suivent. Le serveur MCP a donc
envoyé une chaîne JSON.

**Décision.** `type: object`, `additionalProperties: {type: object}`.
`graal.systems.notification.Notification#vars` est un `Map<String, Object>`, et
`Message.vars` juste au-dessus dans le même fichier est déjà déclaré ainsi.

## 5. `principal_type` / `principal_id` : **le front a raison**

C'est le point invisible sur mocks : si le backend attendait autre chose, le
composant `Can` refuserait tout en production tout en étant vert en mock.

**Ce que le backend attend vraiment**, `AbstractRbacService#hasPermission` et
`R2DbcRoleRepositoryAdapterImpl#findPermissionsForPrincipalAndResource` :

| | |
|---|---|
| `principal_type` | `user`, `client` ou `device` — le `AuthenticationType` en **minuscules** |
| `principal_id` pour un utilisateur | l'identifiant **interne** de l'utilisateur, celui de la table `s_iam.user` |

**`GET /me` rend exactement cet objet** : `UserHandler#findCurrentUser` renvoie
`((InternalAuthentication) a).getUser()`, et c'est le même `User.id` que
`hasPermission` passe en `principal_id`. **Ce n'est ni le `sub` Keycloak, ni un
groupe.** Le `sub` sert à *retrouver* cet utilisateur
(`findUserByRemoteUserId`), il n'est jamais écrit dans `role_assignment`.

**Donc `user` + l'`id` de `GET /me` est correct. Le front n'a rien à changer.**

Deux précisions qui comptent pour l'acte MCP :

- une **Application graal** créée par `POST /applications` porte une revendication
  `user` figée sur son propriétaire : elle est classée `USER` et son
  `principal_id` est celui du propriétaire ;
- l'**« Application graal » du tenant** (`graal-agent`, posée au provisionnement)
  ne porte **pas** cette revendication : son `principal_type` est `client` et son
  `principal_id` est son `clientId`. Elle n'a donc aucun droit tant qu'une
  affectation ne lui en donne pas.

## Conséquences

- Le client `orval` du front doit être régénéré : `Error.errors`,
  `Graph.compatible_framework`, `Notification1.vars`.
- `apps/console/src/mocks/handlers.ts` : `GET /projects` doit rendre un tableau.
- `apps/mcp` : `vars` peut être envoyé comme un objet.
- Les écrans peuvent remplacer leur `mapServerError` par une lecture de
  `error.errors[].field` — au rythme du portage, la convention actuelle continue
  de fonctionner.

## Ce qui n'est PAS vérifié

Rien de tout ceci n'a été confronté à une API qui tourne : `graal-api` n'a jamais
servi une requête. Les preuves sont des tests unitaires sur le mapper réel, sur
les handlers (WebTestClient) et sur le YAML.
