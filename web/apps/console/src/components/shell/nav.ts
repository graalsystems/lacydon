// SPDX-License-Identifier: Apache-2.0
import {
  ActivityIcon,
  ArchiveIcon,
  BadgeCheckIcon,
  BanknoteIcon,
  BlocksIcon,
  BookAIcon,
  BookOpenTextIcon,
  BotIcon,
  BoxIcon,
  BrainCircuitIcon,
  BrickWallIcon,
  CableIcon,
  CodeXmlIcon,
  CpuIcon,
  CreditCardIcon,
  DatabaseZapIcon,
  FileArchiveIcon,
  FileClockIcon,
  FlaskConicalIcon,
  FolderKanbanIcon,
  GaugeIcon,
  GitForkIcon,
  HomeIcon,
  KeyRoundIcon,
  KeySquareIcon,
  LibraryBigIcon,
  LifeBuoyIcon,
  LockKeyholeIcon,
  NetworkIcon,
  NotebookPenIcon,
  PackageIcon,
  PaletteIcon,
  PlayIcon,
  PlugIcon,
  RadioTowerIcon,
  ReceiptTextIcon,
  RouterIcon,
  ScrollTextIcon,
  ServerIcon,
  ShieldCheckIcon,
  ShieldEllipsisIcon,
  SigmaIcon,
  SlidersHorizontalIcon,
  SlidersVerticalIcon,
  SmartphoneIcon,
  SparklesIcon,
  SquareTerminalIcon,
  TagsIcon,
  TicketIcon,
  UsersIcon,
  VaultIcon,
  WorkflowIcon,
  ZapIcon,
  type LucideIcon,
} from 'lucide-react';

/**
 * Deux portées (retour de Vincent du 2026-11-04 : « on a du mal à voir qu'on est dans un projet ») :
 * `project` = les entrées DU projet ouvert (sous `/$tenant/projects/$projectId/…`), coiffées par le bloc
 * « Projet » de la barre latérale ; `organisation` = celles du locataire, regroupées sous son nom.
 * `nav-targets.test.ts` vérifie que la portée d'une entrée dit vrai sur sa cible.
 */
export type NavScope = 'project' | 'organisation';
export type NavGroupId =
  | 'project'
  | 'home'
  | 'build'
  | 'data'
  | 'workspaces'
  | 'ml'
  | 'ai'
  | 'execution'
  | 'settings'
  | 'account'
  | 'billing';
export type NavItemId =
  | 'overview'
  | 'activity'
  | 'projects'
  | 'jobs'
  | 'workflows'
  | 'triggers'
  | 'editor'
  | 'libraries'
  | 'buckets'
  | 'catalog'
  | 'glossary'
  | 'connections'
  | 'kerberosIdentities'
  | 'lineage'
  | 'sql'
  // ADR 0120 : magasins gérés non SQL (graphe, vecteurs, recherche).
  | 'datastores'
  | 'streams'
  | 'jupyter'
  | 'vscode'
  | 'rstudio'
  | 'sessions'
  | 'experiments'
  | 'models'
  | 'endpoints'
  | 'infrastructures'
  | 'instanceTypes'
  // ADR 0120 (décision D4) : la politique des moteurs de magasins, administrateur de la plateforme seul.
  | 'datastoreEngines'
  | 'runtimes'
  | 'devices'
  | 'bridges'
  | 'members'
  | 'roles'
  | 'tokens'
  | 'secrets'
  | 'secretStore'
  | 'kerberos'
  | 'firewall'
  | 'auditTrail'
  | 'audit'
  | 'branding'
  | 'mfa'
  | 'usage'
  | 'quotas'
  | 'tickets'
  | 'invoices'
  | 'transactions'
  | 'paymentMethods'
  | 'subscription'
  | 'pricing'
  // Lot L08 — agents gouvernés et IA souveraine.
  | 'llmGateway'
  | 'llmKeys'
  | 'assistant'
  | 'codeAssistant'
  | 'agents'
  | 'agentPolicies';

/**
 * `permission` : droit sur le LOCATAIRE sans lequel l'entrée est masquée (`Can mode="hide"` posé par
 * `AppSidebar` quand la coquille fournit `guard`) — l'écran garde de toute façon son état « accès
 * refusé ». Les entrées de projet ne sont pas gardées ici : leurs droits portent sur le projet.
 */
export type NavItem = {
  id: NavItemId;
  icon: LucideIcon;
  agent?: boolean;
  permission?: string;
  /**
   * ADR 0089 : `self-hosted-platform` = l'entrée n'existe que pour l'administrateur de la PLATEFORME d'une installation
   * `self-hosted` (page « Abonnement ») — décidé par la garde de `ConsoleShell`, comme `permission`.
   * ADR 0120 : `platform` = l'entrée n'existe que pour l'administrateur de la PLATEFORME (politique des moteurs
   * de magasins), quel que soit le mode de facturation.
   */
  scope?: 'self-hosted-platform' | 'platform';
};
/** `labelled: false` : le groupe n'a pas de libellé à lui — l'en-tête de sa portée en tient lieu. */
export type NavGroup = { id: NavGroupId; scope: NavScope; labelled?: false; items: NavItem[] };

/**
 * Navigation principale. Chaque entrée a un écran depuis le lot L5 (2026-09-28) : `navTarget`
 * (`features/shell/nav-targets.ts`) rend une cible pour TOUTES, et `nav-targets.test.ts` le vérifie
 * en parcourant ce tableau — une entrée ajoutée sans écran fait échouer vitest.
 */
export const NAV_GROUPS: NavGroup[] = [
  {
    // Le projet ouvert : sa vue d'ensemble, puis ce qu'il porte au contrat (`/projects/{id}/…`).
    id: 'project',
    scope: 'project',
    labelled: false,
    items: [
      { id: 'overview', icon: HomeIcon },
      { id: 'jobs', icon: PlayIcon },
      { id: 'workflows', icon: WorkflowIcon },
      // Orchestration (2026-10-10) : déclencheurs sur événement, portés par un projet (`/projects/{id}/triggers`).
      { id: 'triggers', icon: ZapIcon },
      // Lot L07 : connexions de données d'un projet (bases, SFTP, API, HDFS, buckets).
      { id: 'connections', icon: PlugIcon },
      // ADR 0114, lot K2 : les identités Kerberos d'un projet (`/projects/{id}/kerberos-identities`).
      { id: 'kerberosIdentities', icon: KeyRoundIcon },
      { id: 'experiments', icon: FlaskConicalIcon },
      // Lot L5 : endpoints de serving, portés par un projet (`/projects/{id}/endpoints`).
      { id: 'endpoints', icon: BrainCircuitIcon },
      // Lot L08 (ADR 0080) : assistant documentaire, assistant de code, agents et clés sous le projet.
      { id: 'assistant', icon: BookOpenTextIcon, agent: true },
      { id: 'codeAssistant', icon: SquareTerminalIcon, agent: true },
      { id: 'agents', icon: BotIcon, agent: true },
      { id: 'llmKeys', icon: KeySquareIcon, agent: true },
    ],
  },
  {
    // L'organisation : d'abord la liste de ses projets et son activité, sans libellé de groupe.
    id: 'home',
    scope: 'organisation',
    labelled: false,
    items: [
      { id: 'projects', icon: FolderKanbanIcon },
      { id: 'activity', icon: ActivityIcon },
    ],
  },
  {
    // L'éditeur bas-code et les librairies (wheels, requirements, JAR) sont au niveau du tenant.
    id: 'build',
    scope: 'organisation',
    items: [
      { id: 'editor', icon: BlocksIcon },
      { id: 'libraries', icon: FileArchiveIcon },
    ],
  },
  {
    id: 'data',
    scope: 'organisation',
    items: [
      { id: 'buckets', icon: ArchiveIcon },
      { id: 'catalog', icon: LibraryBigIcon },
      // Gouvernance du catalogue (2026-10-19) : le glossaire métier du locataire (`/glossary/terms`).
      { id: 'glossary', icon: BookAIcon },
      // Lot L07 : le lignage, au niveau du tenant (les connexions sont sous le projet).
      { id: 'lineage', icon: GitForkIcon },
      { id: 'sql', icon: DatabaseZapIcon },
      // ADR 0120 : magasins gérés non SQL (Neo4j, Qdrant, Milvus, OpenSearch).
      { id: 'datastores', icon: NetworkIcon },
      // Lot L5 : flux d'évènements (topics Kafka), au niveau du tenant comme au contrat.
      { id: 'streams', icon: RadioTowerIcon },
    ],
  },
  {
    id: 'workspaces',
    scope: 'organisation',
    items: [
      { id: 'jupyter', icon: NotebookPenIcon },
      { id: 'vscode', icon: CodeXmlIcon },
      // Lot L5 : RStudio et IRkernel (revue C13).
      { id: 'rstudio', icon: SigmaIcon },
      // Lot L02 : sessions Python interactives (un noyau relayé par graal-api, ADR 0042 §5).
      { id: 'sessions', icon: SquareTerminalIcon },
    ],
  },
  {
    // Le registre de modèles est au niveau du tenant (`/models`) ; expériences et endpoints, sous le projet.
    id: 'ml',
    scope: 'organisation',
    items: [{ id: 'models', icon: BoxIcon }],
  },
  {
    // Lot L08 (ADR 0080) : passerelle LLM et politiques au niveau du locataire ; clés, assistant
    // documentaire, assistant de code et agents (fil en direct, validations) sous le projet.
    id: 'ai',
    scope: 'organisation',
    items: [
      { id: 'llmGateway', icon: SparklesIcon, agent: true, permission: '/llm/admin' },
      { id: 'agentPolicies', icon: ShieldEllipsisIcon, agent: true, permission: '/agent/read' },
    ],
  },
  {
    // Lot L5 : où et avec quoi s'exécutent jobs, espaces de travail et endpoints.
    id: 'execution',
    scope: 'organisation',
    items: [
      { id: 'infrastructures', icon: ServerIcon },
      { id: 'instanceTypes', icon: CpuIcon },
      // ADR 0120 (D4) : bornes de réplication par moteur, défaut et surcharge par locataire.
      { id: 'datastoreEngines', icon: SlidersVerticalIcon, scope: 'platform' },
      { id: 'runtimes', icon: PackageIcon },
      { id: 'devices', icon: RouterIcon },
      { id: 'bridges', icon: CableIcon },
    ],
  },
  {
    id: 'settings',
    scope: 'organisation',
    items: [
      { id: 'members', icon: UsersIcon },
      { id: 'roles', icon: ShieldCheckIcon },
      { id: 'tokens', icon: KeyRoundIcon, agent: true },
      // Lot L4 : valeurs sensibles lues par les jobs (`unseal.properties`), jamais réaffichées.
      { id: 'secrets', icon: LockKeyholeIcon },
      // ADR 0095 : où vivent les valeurs des secrets — en base (défaut) ou dans le coffre choisi par le client.
      { id: 'secretStore', icon: VaultIcon, permission: '/tenant/admin' },
      // ADR 0114 (KG2e) : le KDC Kerberos géré du locataire, ses principaux, les tickets des membres par SSO.
      { id: 'kerberos', icon: TicketIcon, permission: '/tenant/admin' },
      // Lot L5 : règles d'accès réseau du tenant.
      { id: 'firewall', icon: BrickWallIcon },
      // R2.4 : le journal d'audit des ACTIONS (humaines et d'agents), puis les connexions.
      { id: 'auditTrail', icon: FileClockIcon },
      { id: 'audit', icon: ScrollTextIcon },
      // F9.11 : nom, logo, couleur principale et thème de connexion du locataire.
      { id: 'branding', icon: PaletteIcon },
      // F8.8 : double facteur imposé aux administrateurs ou à tous, dans le realm du locataire.
      { id: 'mfa', icon: SmartphoneIcon },
    ],
  },
  {
    // Lot L5 : ce que le tenant consomme, ses limites, et le support.
    id: 'account',
    scope: 'organisation',
    items: [
      { id: 'usage', icon: GaugeIcon },
      { id: 'quotas', icon: SlidersHorizontalIcon },
      { id: 'tickets', icon: LifeBuoyIcon },
    ],
  },
  {
    // Lot L01 (2026-10-10) : factures, transactions et moyens de paiement du locataire, au niveau
    // du tenant comme au contrat. Lecture et écriture exigent `/tenant/admin` (sauf « Tarifs », ADR 0089).
    id: 'billing',
    scope: 'organisation',
    items: [
      // ADR 0089 (chantier 5) : l'abonnement au vCPU d'une installation self-hosted.
      // ADR 0089 : la grille et la calculatrice — tout membre du locataire, dans les deux modes.
      { id: 'pricing', icon: TagsIcon },
      { id: 'subscription', icon: BadgeCheckIcon, scope: 'self-hosted-platform' },
      { id: 'invoices', icon: ReceiptTextIcon },
      { id: 'transactions', icon: BanknoteIcon },
      { id: 'paymentMethods', icon: CreditCardIcon },
    ],
  },
];

/** Les groupes d'une portée, dans l'ordre de `NAV_GROUPS` (barre latérale et palette ⌘K). */
export const navGroupsOf = (scope: NavScope): NavGroup[] =>
  NAV_GROUPS.filter((group) => group.scope === scope);
