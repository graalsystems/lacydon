# ADR 0080 — La passerelle LLM, le RAG, les assistants et la gouvernance des agents vivent dans un contexte `ai` de graal-api

**Date** : 2026-10-10 · **Statut** : acceptée le 2026-11-15 (§6 réduit) · **Portée** : `backend/` (nouveau contexte
`graal.systems.ai`, filtre d'assemblage `graal.systems.app.agents`), `deploy/graal` (composant
`llm`), `runtime-images/llm-cpu`, `web/apps/{console,mcp}` · **Lignes du registre** : F7.5, F7.6,
F7.7, F8.3–F8.7, F6.3, F2.6, F5.6 (notes 3.5, 3.6, 3.7, 3.8 et 3.10 de
`docs/strategie/registre-des-ecarts.md`)

## Contexte

Le site annonce une IA générative souveraine (passerelle LLM sur les modèles du client, RAG sur ses
documents, assistant de code, pipeline décrit en langage naturel, documentation des jeux de données)
et des agents gouvernés (politiques par agent, validation humaine des actions sensibles, révocation
immédiate, fil des appels en direct). Rien de tout cela n'existait (`0 vllm, litellm, ollama, openai,
pgvector`). Le programme « graal complet » du 2026-10-10 demande que ces fonctions tournent par
défaut, sans 501.

## Décision

### 1. Un dixième contexte, `ai`, dans graal-api

Passerelle, RAG, assistants, dérive et gouvernance des agents forment le contexte
`graal.systems.ai` (couches hexagonales habituelles : modèle, `port`, `adapter`, `domain`, `api`,
`jdbc`, `upstream`). Il porte ses tables dans un schéma `s_ai` (changelog
`db.changelog-ai-master.xml`). Il ne dépend que de la plateforme ; ce dont il a besoin des autres
contextes passe par des ponts d'`app` (`AiBridges`) ou, pour une lecture d'existence et de
rattachement, par une requête en lecture seule sur leurs tables (même choix que
`R2dbcSocialRepositoryAdapterImpl`). `ModularityTest` et `HexagonalArchitectureTest` passent de neuf à
dix contextes. Pourquoi pas `system` : c'est déjà le plus gros contexte, et d'autres lots y
travaillent en parallèle.

### 2. La passerelle est dans graal-api, compatible OpenAI

- `POST /llm/v1/chat/completions` (SSE si `stream: true`), `POST /llm/v1/embeddings`,
  `GET /llm/v1/models`, sous `/api/v1`. Un client OpenAI (Continue, jupyter-ai, LangChain, le SDK
  `openai`) s'y branche par son URL de base.
- **Deux façons de s'authentifier** : un jeton graal (utilisateur, agent, identité ; droit
  `/llm/use` sur le projet nommé par `X-Graal-Project`), ou une **clé de projet** `gk1.<locataire>.<id>.<secret>`
  (`Authorization: Bearer`), acceptée SOUS `/api/v1/llm/v1/` SEULEMENT, comme un jeton de run sous
  `/iceberg/` (ADR 0029). La clé n'est stockée qu'en empreinte SHA-256 ; elle est rendue en clair une
  fois, à la création ; elle se révoque.
- **Fournisseurs** par locataire (`/llm/providers`, URL d'un serveur compatible OpenAI : vLLM, Ollama,
  llama.cpp, TGI…, clé scellée par le coffre de l'ADR 0015) et **modèles** exposés sous un alias
  (`/llm/models`). Un fournisseur **de plateforme** (`graal.ai.platform-provider.*`, le composant
  `llm` du chart) sert tous les locataires par défaut.
- **Budgets** de jetons par projet et par jour ou par mois (`/llm/budgets`) : réservation atomique
  avant l'appel (estimation du prompt + `max_tokens`), réconciliation après. Au-delà : **429
  `llm_quota_exceeded`** avec `Retry-After`. Sans budget écrit, un plafond par défaut s'applique
  (`graal.ai.default-daily-token-limit`).
- **Masquage des données personnelles** avant l'envoi au modèle (courriel, téléphone, IBAN contrôlé
  par sa clé, NIR contrôlé par sa clé, SIREN/SIRET contrôlés par Luhn), actif par défaut par projet.
- **Journal d'usage** (`/llm/usages`) : métadonnées seulement (modèle, jetons, latence, statut,
  nombre de masquages, appelant). Jamais le contenu. Chaque appel est aussi une ligne du journal
  d'audit des actions (R2.4), comme toute écriture.
- Erreurs au format OpenAI (`{"error":{"message","type","code"}}`) sur `/llm/v1/**` ; format graal
  ailleurs.

### 3. Le modèle par défaut tourne sans GPU

Le chart déploie `llm` (Ollama, MIT) avec un petit modèle ouvert **cuit dans l'image**
(`runtime-images/llm-cpu` : Qwen2.5-0.5B-Instruct, Apache-2.0, et nomic-embed-text v1.5,
Apache-2.0) : aucun téléchargement à l'exécution, donc rien à ouvrir en sortie, et l'installation
hors ligne reste possible. Pod PSA restricted, uid 10001, rootfs en lecture seule. vLLM (Apache-2.0)
sur GPU est un fournisseur comme un autre.

### 4. RAG dans le PostgreSQL de graal

Index, documents et morceaux dans `s_ai` ; les vecteurs en `real[]`. Si l'extension `vector`
(pgvector) est disponible, graal-api la crée et pose un index HNSW partiel par index RAG (dimension
connue à la création) et la recherche passe par l'opérateur `<=>` ; sinon la similarité cosinus est
calculée en SQL. La fonction marche donc partout, et plus vite là où pgvector est installé. Ingestion :
texte, Markdown, PDF (PDFBox, Apache-2.0), ou le résultat d'une requête en lecture seule sur un
entrepôt (une ligne = un morceau). Réponse sourcée : les morceaux retrouvés sont numérotés, le modèle
doit citer `[n]`, la réponse rend les sources.

### 5. Assistants sur la passerelle

`POST /assist/code` (compléter, expliquer, générer), `POST /graphs/generate` (pipeline décrit en
langage naturel → DAG low-code contraint par le guide du schéma, nettoyé de toute clé S3 en clair, puis
vérifié par le moteur, avec une correction si le moteur refuse), `POST /assist/tables/describe`
(schéma du catalogue + échantillon lu sous les droits de l'appelant + profil → description proposée ;
`apply: true` l'écrit au catalogue, marquée `graal.ai.description = generated` jusqu'à validation
humaine). Tous comptent dans le budget du projet.

Dans les espaces de travail, Continue (code-server) et jupyter-ai (Jupyter) se branchent sur la
passerelle comme sur n'importe quel serveur OpenAI : URL de base `…/api/v1/llm/v1` et une clé de
projet. Aucune clé n'est injectée dans la spec du pod (règle 9 de `backend/CLAUDE.md`) : l'utilisateur
crée la sienne dans la console.

### 5 bis. Dérive des modèles servis

`POST /endpoints/{endpointId}/samples` journalise les entrées d'un modèle servi (table
`s_ai.inference_sample`) ; `GET /endpoints/{endpointId}/drift` compare une fenêtre de référence
(par défaut les 7 jours qui précèdent) à la fenêtre courante (24 h) : PSI par variable (classes aux
quantiles de la référence, ou catégories) et Kolmogorov-Smirnov à deux échantillons avec sa p-valeur.
C'est l'interface que le serving alimente ; Evidently (Apache-2.0), cité par la note 3.7, reste une
option pour des rapports plus riches.

### 6. Gouvernance des agents : dans graal-api, pas seulement dans le MCP

> **Amendement du 2026-11-15 (décision D14, `docs/strategie/offre-2026-11/proposition.md` §2.4) : §6 réduit.**
> graal garde, pour tout client MCP, l'IAM de **son** API (portée, plafonds, révocation `AGENT_REVOKED`) et les
> validations pour les clients non gouvernés. Le moteur de décision du travail est dans Choregos : **une
> écriture, une décision**. Plus aucune fonction de validation nouvelle dans graal, pas d'`approval` graal juste
> avant une étape `a2a` qui valide déjà, et le 202 `approval_required` n'est pas changé en erreur. Agents du
> locataire (#752) : fermée ; restent `exploitation`, `data-engineer` et des assistants data étroits. Le texte
> ci-dessous décrit l'état construit ; il n'est pas étendu.

- **Politique** par agent (`/agent-policies`) : une identité ou une Application (son `clientId`),
  les opérations du contrat permises (motifs d'`operationId`), les projets, un plafond de requêtes par
  heure, des heures d'activité, les opérations **soumises à validation**.
- Un `WebFilter` d'assemblage (`AgentPolicyWebFilter`, après la chaîne de sécurité) fait correspondre
  chaque requête d'un jeton machine à son `operationId` (`ContractOperations`) et applique la
  politique : **403 nommé** hors politique, **403 `AGENT_REVOKED`** dès la révocation (à la requête
  suivante, sans attendre l'expiration du jeton), **202 `approval_required`** pour une opération
  soumise à validation.
- **Validation** : la demande est stockée (corps chiffré par le coffre, empreinte, expiration) ;
  l'écran « Validations » la montre ; l'approbateur doit être un humain **ré-authentifié**
  (`auth_time` du jeton de moins de 5 minutes), différent de l'agent et du créateur de son identité.
  L'agent rejoue sa requête avec `X-Graal-Approval: <id>` : elle passe une fois, si son empreinte est
  celle qui a été approuvée. Les deux acteurs sont dans le journal d'audit.
- **Fil en direct** : chaque appel d'un agent (permis, refusé, en attente) est enregistré et diffusé
  en SSE (`GET /agent-activity/stream`) ; l'écran « Agents » le montre. Entre répliques, l'identifiant
  de chaque appel passe par `ReplicaBus` (`LISTEN`/`NOTIFY`, canal `graal_agent_activity`) et chaque
  réplique le relit en base ; la liste (`GET /agent-activity`) est en base.
- **Agents intégrés** (exploitation, data engineer) : un runtime TypeScript dans `apps/mcp` qui
  réutilise en processus les outils MCP, sur la passerelle, sous l'identité et la politique de chaque
  agent.

### 7. MCP

Douze outils ajoutés, tous en **lecture** (leurs `POST` ne créent rien, mais consomment le budget
du projet) : `llm_chat`, `list_llm_models`, `list_rag_indexes`, `search_documents`,
`ask_documents`, `generate_pipeline`, `describe_table` (`apply: false` toujours ; écrire reste
`set_table_description`), `get_drift`, `list_agents`, `list_agent_activity`,
`get_approval_status`, `run_agent`. Le compte de l'ADR 0033 passe de **58 à 70 outils : 53 en
lecture, 17 en écriture, dont 4 destructifs sur option, 66 par défaut** (`READ_TOOL_COUNT`,
`WRITE_TOOL_COUNT`, `TOOL_COUNT`, `DEFAULT_TOOL_COUNT` de `src/tools/index.ts`, vérifiés par
`test/contract.test.ts`). Aucun outil n'expose la décision sur une validation, les politiques, la
révocation, les clés ni les budgets : ce sont des gestes humains. Toute écriture existante rend un
202 `approval_required` comme un résultat `pending_approval` et accepte `approval_id`, qui rejoue la
même requête avec `X-Graal-Approval` sur sa seule requête d'écriture ; les refus de §6 et le 429
`llm_quota_exceeded` sont des `kind` nommés. `run_agent` (et `pnpm -C web/apps/mcp agent`) lance les
agents intégrés `exploitation` et `data-engineer`, dont les listes blanches ne contiennent que des
lectures.

## Conséquences

- Un contexte, un schéma et un composant de chart de plus ; les gardes d'architecture comptent dix
  contextes.
- Le contenu des prompts ne quitte jamais graal-api vers un journal. Le masquage est par règles : il
  ne prétend pas tout trouver (un nom propre n'est pas masqué) ; Presidio reste une option future.
- Le serveur MCP n'est plus le seul garde-fou des agents : un agent qui appelle l'API directement est
  soumis à la même politique.

## Ce qui ferait changer d'avis

- Un besoin de routage multi-fournisseur avancé (repli, équilibrage) : LiteLLM (MIT) en amont, la
  passerelle graal gardant clés, budgets et journal.
