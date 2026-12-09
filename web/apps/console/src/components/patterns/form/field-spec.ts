// SPDX-License-Identifier: Apache-2.0
/**
 * Description déclarative d'un champ. `ResourceForm` sait rendre ces types-là et seulement
 * ceux-là : un écran de portage décrit ses champs, il n'écrit pas de `<input>`.
 *
 * `label` et `description` arrivent **déjà traduits** (le registre des types de job reçoit `t`
 * en paramètre) : aucun texte en dur ne peut donc entrer par ici.
 */
export type FieldOption = { value: string; label: string };

export type FieldKind =
  | 'text'
  | 'textarea'
  | 'number'
  | 'select'
  | 'switch'
  /** `Record<string, string>` — labels, variables d'environnement, `--conf` Spark. */
  | 'keyvalue'
  /** `string[]` — paramètres positionnels, fichiers additionnels. */
  | 'list'
  /** `string[]` — un script, une ligne par entrée (`BashOptions.lines` du contrat). */
  | 'script'
  /** Expression cron validée (`validateCron`). */
  | 'cron'
  /**
   * Valeur secrète saisie une fois (valeur d'un secret, mot de passe initial, `client_secret`) :
   * champ masqué, sans saisie automatique ni correcteur. Le formulaire ne la reçoit jamais du
   * serveur — un secret se saisit, il ne se relit pas.
   */
  | 'secret'
  /**
   * Texte long en chasse fixe, saisi OU importé d'un fichier lu dans le navigateur (kubeconfig,
   * certificat, clé publique). Le fichier ne quitte le poste que dans la requête du formulaire ;
   * rien n'est journalisé. `accept` restreint le sélecteur (`.yaml,.kubeconfig`), au-delà de
   * `TEXTFILE_MAX_BYTES` l'import est refusé (erreur de champ `fileTooLarge`).
   */
  | 'textfile'
  /**
   * `Record<string, string>[]` — une liste de LIGNES à colonnes fixes (`columns`), chacune un choix
   * (`select`) ou une saisie (`text`) : les connexions liées d'un job (connexion, rôle, préfixe, ADR 0109).
   * `max` borne le nombre de lignes. Une ligne entièrement vide reste affichée tant qu'on la saisit ;
   * c'est `toPayload` qui décide de l'émettre ou non.
   */
  | 'rows';

/** Une colonne d'un champ `rows`. */
export type FieldColumn = {
  name: string;
  /** Libellé déjà traduit (en-tête accessible de la colonne, `aria-label` de chaque contrôle). */
  label: string;
  kind: 'select' | 'text';
  options?: FieldOption[];
  placeholder?: string;
  /** Saisie en chasse fixe (identifiant, préfixe de variables). */
  mono?: boolean;
  /** Valeur de la cellule d'une ligne ajoutée (défaut : vide). */
  initial?: string;
};

export type FieldSpec = {
  name: string;
  kind: FieldKind;
  label: string;
  description?: string;
  placeholder?: string;
  required?: boolean;
  options?: FieldOption[];
  rows?: number;
  min?: number;
  max?: number;
  /** Champ masqué tant que la condition est fausse (remplace les `*ngIf` du legacy). */
  visibleWhen?: (values: Record<string, unknown>) => boolean;
  /** Occupe les deux colonnes de la grille. */
  wide?: boolean;
  /** `textfile` : extensions ou types MIME proposés par le sélecteur de fichier. */
  accept?: string;
  /** `rows` : les colonnes de chaque ligne. */
  columns?: FieldColumn[];
};

/** Taille maximale d'un fichier importé dans un champ `textfile` (1 Mio). */
export const TEXTFILE_MAX_BYTES = 1024 * 1024;

export const visibleFields = (fields: FieldSpec[], values: Record<string, unknown>): FieldSpec[] =>
  fields.filter((field) => !field.visibleWhen || field.visibleWhen(values));
