# ADR 0123 — Le catalogue et le glossaire en ressources MCP

**Date** : 2026-11-19 · **Statut** : proposée · **Portée** : serveur MCP (`web/apps/mcp/src/resources.ts`),
lecture seule, aucun changement du contrat REST · **Complète** : l'ADR 0081 (catalogue MCP) et la couche de
gouvernance du catalogue (contrat 929e8437).

## Contexte

Le serveur MCP expose le catalogue par des **outils** (`search_catalog`, `get_table`, `list_glossary_terms`…) :
un agent les appelle au fil d'une conversation. Une **base de connaissances** fait autre chose : elle copie ce
qu'un serveur publie, l'indexe, le rafraîchit selon un planning et le cite. Le protocole MCP a pour cela les
**ressources** (`resources/list`, `resources/read`), que le serveur graal n'exposait pas. Tranibor, produit
autonome, lit désormais les ressources de tout serveur MCP déclaré comme connecteur (son ADR 0191) : sans
ressources côté graal, rien du catalogue n'arrive dans ses bases, et aucun des deux produits ne doit nommer
l'autre.

## Décision

1. **Chaque table et chaque terme du glossaire est une ressource.** URI `graal://catalog/<couche>/<base>/<table>`
   (les `technical_name`, que graal-api résout) et `graal://glossary/<id>`, type `text/markdown`. Le `name` est
   `<couche>.<base>.<table>` ou `glossary.<id>`, le `title` le nom affiché.
2. **La liste est complète, ou elle échoue.** Un lecteur retire de sa base ce que la liste ne porte plus : une
   liste tronquée y effacerait des documents. Une page Spring est suivie jusqu'à sa dernière page (100 au plus) ;
   au-delà de 5 000 ressources, `resources/list` est une erreur qui le dit.
3. **Version** : le `updated` que rend graal-api, en `annotations.lastModified` ; sans lui, le lecteur relit et
   compare l'empreinte.
4. **Le document** : un en-tête Open Knowledge Format (`type: Table` ou `GlossaryTerm`, `title`, `tags`,
   `owner`, `sources`), puis la description, le `qualified_name` et la requête d'exemple, le propriétaire, la
   certification, la qualité du dernier run, les termes du glossaire et le tableau des colonnes (type, nullabilité,
   classification, description). Une table `dropped` ou certifiée `deprecated` est `status: deprecated` (un lecteur
   ne la sert plus) ; une certification `certified` devient `verified` (par, le).
5. **Rien de secret** : ni emplacement (`uri`, `public_uri`) ni propriété Iceberg n'entrent dans le document ; le
   reste passe par `scrubCatalog`, comme pour `get_table`.
6. **Droits** : les ressources se lisent sous l'identité de la session, comme les outils ; graal-api filtre ce
   qu'elle peut lire. Elles sont servies à tout profil (ce sont des lectures) et n'appellent que des `GET` du
   contrat, que `test/contract.test.ts` vérifie (`RESOURCE_OPERATIONS`).
7. **Une ressource inconnue** (table ou terme absent, clé qui n'est pas un nom de catalogue) répond le code du
   protocole `-32002`, sans autre appel que celui qui a rendu 404.

## Conséquences

- Une base de connaissances branchée sur ce serveur (Tranibor, ou tout lecteur de ressources MCP) copie le
  catalogue et le glossaire, et les suit : une table ajoutée arrive, une table retirée part, une table
  dépréciée cesse d'être servie.
- Le compte d'**outils** ne change pas (ADR 0081) : les ressources ne sont pas des outils.
- Une liste coûte un appel par couche et par base ; une lecture de table, deux (la table, ses colonnes).

## Alternatives écartées

- **Un outil `export_catalog`** : un lecteur générique ne le connaît pas ; les ressources sont le mécanisme du
  protocole.
- **Pousser vers la base de connaissances** : graal devrait connaître un produit tiers et ses jetons ; c'est au
  lecteur de tirer.
