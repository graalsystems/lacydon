// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { en } from '@/i18n/locales/en';
import { fr } from '@/i18n/locales/fr';
import { maskSecrets, SECRET_MASK } from './job-type-options';
import {
  BINDINGS_KEY,
  EMPTY_CATALOGS,
  JOB_TYPE_REGISTRY,
  JOB_TYPES,
  jobDefaults,
  NO_CHOICE,
  toJobPayload,
} from './job-types';

/**
 * L'éditeur des options d'un job EXISTANT (onglets Résumé et Définition, 2026-11-04) : mêmes champs
 * que l'assistant, et un PATCH qui ne touche QUE ce que l'utilisateur a changé.
 */
const identity = ((key: string) => key) as never;

const DOCKER = {
  type: 'docker',
  image: 'harbor.exemple.fr/energie/politiques:2.3.1',
  command: 'python -m politiques.controle',
  instance_type: 'standard-4',
  env: { LOG_LEVEL: 'info' },
  init_steps: [{ name: 'migrations', image: 'harbor.exemple.fr/energie/migrations:1.0.0', command: 'true' }],
  credentials: 'enc:v1:registre',
};
const DBT = {
  type: 'dbt',
  command: 'dbt build --select marts',
  adapter: 'trino',
  target: 'prod',
  docker_image: 'harbor.exemple.fr/energie/dbt-energie:1.8.4',
  project_dir: '/opt/dbt/energie',
  instance_type: 'standard-4',
};

describe('éditeur des options d’un job existant', () => {
  it.each(JOB_TYPES)('%s : rouvert et renvoyé sans modification, les options sont identiques', (type) => {
    const options = toJobPayload('prj', { ...jobDefaults(type), name: 'essai' })['options'] as Record<
      string,
      unknown
    >;
    const editor = JOB_TYPE_REGISTRY[type].editor(options);
    expect(editor.toOptions(editor.values)).toEqual(options);
    expect(editor.changed(editor.values)).toBe(false);
    expect(editor.schema.safeParse(editor.values).success).toBe(true);
  });

  it('docker : image, commande et type d’instance lus ; init_steps et credentials gardés, lus seulement', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor(DOCKER);
    expect(editor.values).toMatchObject({
      image: DOCKER.image,
      command: DOCKER.command,
      instanceType: 'standard-4',
      env: { LOG_LEVEL: 'info' },
    });
    expect(editor.unedited.sort()).toEqual(['credentials', 'init_steps']);
    // L'image d'un job docker EST `options.image` : pas de champ `docker_image` en plus.
    expect(editor.fields(identity, EMPTY_CATALOGS).map((field) => field.name)).not.toContain('dockerImage');
  });

  it('docker : changer l’image n’émet que le remplacement de l’image', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor(DOCKER);
    const after = editor.toOptions({ ...editor.values, image: 'harbor.exemple.fr/energie/politiques:2.4.0' });
    expect(toJsonPatch({ options: DOCKER }, { options: after })).toEqual([
      { op: 'replace', path: '/options/image', value: 'harbor.exemple.fr/energie/politiques:2.4.0' },
    ]);
  });

  it('docker : une image invalide n’est refusée que si on la saisit', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor({ ...DOCKER, port: 'http' });
    // `port: http` vient du serveur : intact, il passe ; l'image saisie avec une espace, non.
    expect(editor.schema.safeParse(editor.values).success).toBe(true);
    const result = editor.schema.safeParse({ ...editor.values, image: 'mauvaise image' });
    expect(result.success).toBe(false);
    expect(result.error?.issues.map((issue) => issue.path[0])).toEqual(['image']);
  });

  it('dbt : commande, cible, profil, image et dossier du projet sont des champs', () => {
    const editor = JOB_TYPE_REGISTRY.dbt.editor(DBT);
    const names = editor.fields(identity, EMPTY_CATALOGS).map((field) => field.name);
    expect(names).toEqual(
      expect.arrayContaining(['command', 'adapter', 'target', 'profile', 'dockerImage', 'projectDir']),
    );
    expect(names.filter((name) => name === 'dockerImage')).toHaveLength(1);
    expect(editor.unedited).toEqual([]);
    const after = editor.toOptions({ ...editor.values, target: 'recette', projectDir: '/opt/dbt/v2' });
    expect(toJsonPatch(DBT, after)).toEqual([
      { op: 'replace', path: '/target', value: 'recette' },
      { op: 'replace', path: '/project_dir', value: '/opt/dbt/v2' },
    ]);
  });

  it('tout type autre que docker peut surcharger son image (`docker_image`)', () => {
    const editor = JOB_TYPE_REGISTRY.python.editor({ type: 'python', module: 'main' });
    const after = editor.toOptions({ ...editor.values, dockerImage: 'harbor.exemple.fr/p/python:3.13' });
    expect(after).toEqual({
      type: 'python',
      module: 'main',
      docker_image: 'harbor.exemple.fr/p/python:3.13',
    });
  });

  it('une valeur absente du catalogue reste proposée par le sélecteur', () => {
    const editor = JOB_TYPE_REGISTRY.dbt.editor({ ...DBT, adapter: 'postgres', instance_type: 'retire-8' });
    const fields = editor.fields(identity, EMPTY_CATALOGS);
    const values = (name: string) =>
      fields.find((field) => field.name === name)?.options?.map((option) => option.value);
    // `postgres` est dans le catalogue des adaptateurs (trino, postgres, duckdb) : pas de doublon.
    expect(values('adapter')).toEqual(['trino', 'postgres', 'duckdb']);
    expect(values('instanceType')).toContain('retire-8');
  });

  it('variables d’environnement : vidées, elles quittent les options', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor(DOCKER);
    expect(editor.toOptions({ ...editor.values, env: {} })).not.toHaveProperty('env');
    expect(editor.toOptions({ ...editor.values, env: { LOG_LEVEL: 'debug' } })['env']).toEqual({
      LOG_LEVEL: 'debug',
    });
  });

  it('sas : le mot de passe scellé du dépôt n’est jamais relu, ni effacé par un champ laissé vide', () => {
    const sas = {
      type: 'sas',
      program: 'programmes/rapport.sas',
      repository: {
        type: 'git',
        url: 'https://git.exemple.fr/sas.git',
        revision: 'main',
        password: 'enc:v1:x',
      },
      instance_type: 'standard-4',
    };
    const editor = JOB_TYPE_REGISTRY.sas.editor(sas);
    expect(editor.values['repositoryPassword']).toBeUndefined();
    expect(editor.values['sasArchive']).toBe(NO_CHOICE);
    const after = editor.toOptions({ ...editor.values, repositoryRevision: 'v2' });
    expect(toJsonPatch(sas, after)).toEqual([{ op: 'replace', path: '/repository/revision', value: 'v2' }]);
    // Ressaisi, il part (graal-api le scelle) ; l'aide du champ dit qu'une valeur est gardée.
    expect(
      (
        editor.toOptions({ ...editor.values, repositoryPassword: 'neuf' })['repository'] as Record<
          string,
          unknown
        >
      )['password'],
    ).toBe('neuf');
    const password = editor
      .fields(identity, EMPTY_CATALOGS)
      .find((field) => field.name === 'repositoryPassword');
    expect(password?.description).toBe('jobs.fields.secretKept');
  });

  it('low-code : le DAG n’est pas un champ, il est gardé tel quel', () => {
    const options = { type: 'lowcode', mode: 'pandas', definition: { tasks: [{ id: 'a' }] } };
    const editor = JOB_TYPE_REGISTRY.lowcode.editor(options);
    expect(editor.fields(identity, EMPTY_CATALOGS).map((field) => field.name)).not.toContain('definition');
    expect(editor.unedited).toEqual(['definition']);
    expect(editor.toOptions({ ...editor.values, mode: 'polars' })).toEqual({ ...options, mode: 'polars' });
  });

  it('un secret relu est masqué, à toute profondeur ; le NOM d’un secret (`password_env`) ne l’est pas', () => {
    expect(
      maskSecrets({
        credentials: 'enc:v1:a',
        password_env: 'PG_PASSWORD',
        steps: [{ token: 't', name: 'n' }],
      }),
    ).toEqual({
      credentials: SECRET_MASK,
      password_env: 'PG_PASSWORD',
      steps: [{ token: SECRET_MASK, name: 'n' }],
    });
  });

  it('les nouveaux libellés existent en fr et en en', () => {
    for (const locale of [fr, en]) {
      const fields = locale.jobs.fields as Record<string, string>;
      for (const key of ['dockerImage', 'dockerImageHelp', 'projectDir', 'projectDirHelp', 'secretKept'])
        expect(fields[key], key).toBeTruthy();
      expect(locale.jobs.summary.title).toContain('{{type}}');
    }
  });
});

describe('connexions réseau d’un job (`options.connections`, retour du 2026-11-06)', () => {
  const PROJECT = {
    ...EMPTY_CATALOGS,
    projectConnections: [
      { value: 'cnx_api_odre', label: 'api-odre · http' },
      { value: 'cnx_s3_energie', label: 's3-energie · s3' },
    ],
  };

  it('un champ de liste à choisir parmi les connexions du projet, pour tout type, plus une clé lue en JSON', () => {
    const editor = JOB_TYPE_REGISTRY.python.editor({
      type: 'python',
      module: 'main',
      instance_type: 'standard-4',
      connections: ['cnx_api_odre'],
    });
    const field = editor.fields(identity, PROJECT).find((item) => item.name === 'networkConnections');
    expect(field).toMatchObject({ kind: 'list', options: PROJECT.projectConnections });
    expect(editor.values['networkConnections']).toEqual(['cnx_api_odre']);
    expect(editor.unedited).not.toContain('connections');
    expect(editor.networkField).toBe('networkConnections');
    expect(editor.connectionFields).toContain('networkConnections');
  });

  it('dlt : son propre champ porte `connections` (pas de doublon), choisi parmi les connexions du projet', () => {
    const editor = JOB_TYPE_REGISTRY.dlt.editor({ type: 'dlt', module: 'm', connections: ['cnx_api_odre'] });
    const names = editor.fields(identity, PROJECT).map((item) => item.name);
    expect(names).toContain('dltConnections');
    expect(names).not.toContain('networkConnections');
    expect(editor.networkField).toBe('dltConnections');
    const field = editor.fields(identity, PROJECT).find((item) => item.name === 'dltConnections');
    expect(field?.options).toEqual(PROJECT.projectConnections);
  });

  it('intactes, aucune opération ; une connexion ajoutée, une seule opération sur `connections`', () => {
    const job = { options: { type: 'python', module: 'main', connections: ['cnx_api_odre'] } };
    const editor = JOB_TYPE_REGISTRY.python.editor(job.options);
    expect(toJsonPatch(job, { options: editor.toOptions(editor.values) })).toEqual([]);
    const patch = toJsonPatch(job, {
      options: editor.toOptions({ ...editor.values, networkConnections: ['cnx_api_odre', 'cnx_s3_energie'] }),
    });
    expect(patch.map((operation) => operation.path)).toEqual(['/options/connections']);
  });

  it('le libellé « Connexions réseau » existe en fr et en en', () => {
    for (const locale of [fr, en]) {
      const fields = locale.jobs.fields as Record<string, string>;
      expect(fields['networkConnections']).toBeTruthy();
      expect(fields['networkConnectionsHelp']).toBeTruthy();
      expect(locale.jobs.summary.platformImage).toContain('{{type}}');
    }
  });
});

describe('connexions liées d’un job (ADR 0109) : un champ commun à tous les types', () => {
  const BOUND = {
    type: 'python',
    module: 'main',
    instance_type: 'standard-4',
    connection_bindings: [
      { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'SOURCE_PG' },
      { connection_id: 'cnx_s3_energie', role: 'destination', prefix: 'LAKE' },
    ],
  };

  it('intactes, aucune opération de PATCH ; modifiées, une seule opération sur la liaison', () => {
    const editor = JOB_TYPE_REGISTRY.python.editor(BOUND);
    expect(editor.unedited).not.toContain('connection_bindings');
    expect(toJsonPatch(BOUND, editor.toOptions(editor.values))).toEqual([]);
    const rows = editor.values[BINDINGS_KEY] as Record<string, string>[];
    const values = {
      ...editor.values,
      [BINDINGS_KEY]: [rows[0], { ...rows[1], prefix: 'DESTINATION__S3' }],
    };
    expect(editor.bindingsChanged(values)).toBe(true);
    // `toJsonPatch` remplace une liste entière : une opération, sur les liaisons seules.
    expect(toJsonPatch(BOUND, editor.toOptions(values))).toEqual([
      {
        op: 'replace',
        path: '/connection_bindings',
        value: [BOUND.connection_bindings[0], { ...BOUND.connection_bindings[1], prefix: 'DESTINATION__S3' }],
      },
    ]);
  });

  it('ajoutées à un job qui n’en avait pas : `add`, et une ligne vide n’est jamais émise', () => {
    const options = { type: 'bash', lines: ['echo ok'] };
    const editor = JOB_TYPE_REGISTRY.bash.editor(options);
    expect(editor.values[BINDINGS_KEY]).toEqual([]);
    const values = {
      ...editor.values,
      [BINDINGS_KEY]: [
        { connection_id: 'cnx_api_odre', role: 'source', prefix: ' ODRE ' },
        { connection_id: '', role: 'source', prefix: '' },
      ],
    };
    expect(toJsonPatch(options, editor.toOptions(values))).toEqual([
      {
        op: 'add',
        path: '/connection_bindings',
        value: [{ connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' }],
      },
    ]);
    // Toutes retirées : `remove`, pas une liste vide.
    const bound = JOB_TYPE_REGISTRY.python.editor(BOUND);
    expect(toJsonPatch(BOUND, bound.toOptions({ ...bound.values, [BINDINGS_KEY]: [] }))).toEqual([
      { op: 'remove', path: '/connection_bindings' },
    ]);
  });

  it('l’assistant les émet dans `options`, et « Dupliquer » les reprend', () => {
    const payload = toJobPayload('prj', {
      ...jobDefaults('spark'),
      name: 'essai',
      [BINDINGS_KEY]: [{ connection_id: 'cnx_pg_conso', role: 'source', prefix: 'PG' }],
    });
    expect((payload['options'] as Record<string, unknown>)['connection_bindings']).toEqual([
      { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'PG' },
    ]);
    expect(toJobPayload('prj', { ...jobDefaults('spark'), name: 'essai' })['options']).not.toHaveProperty(
      'connection_bindings',
    );
  });
});

describe('éditeur d’un job beam : Java ou Python (§3.22)', () => {
  const JAVA = {
    type: 'beam',
    main_library: { type: 'file', key: 'libs/pipeline.jar' },
    main_class_name: 'fr.exemple.Comptage',
    properties: { 'beam.debug': 'true' },
    runner: 'direct',
    instance_type: 'standard-4',
    // Écrit par une console d'avant : masqué sous le DirectRunner, mais gardé tel quel.
    job_manager_instance_type: 'standard-4',
  };
  const PYTHON = {
    type: 'beam',
    language: 'python',
    module: 'pipelines.comptage',
    runner: 'flink',
    instance_type: 'standard-4',
    job_manager_instance_type: 'standard-4',
    task_manager_instance_type: 'standard-4',
    number_task_managers: 2,
  };
  const shownFields = (options: Record<string, unknown>, values?: Record<string, unknown>) => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(options);
    const current = values ?? editor.values;
    return editor
      .fields(identity, EMPTY_CATALOGS)
      .filter((field) => !field.visibleWhen || field.visibleWhen(current))
      .map((field) => field.name);
  };

  it('un job Java d’avant (sans `language`) se relit en Java, et repart sans aucune opération', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(JAVA);
    expect(editor.values).toMatchObject({ beamLanguage: 'java', mainLibrary: 'libs/pipeline.jar' });
    const shown = shownFields(JAVA);
    expect(shown).toEqual(expect.arrayContaining(['beamLanguage', 'mainLibrary', 'mainClassName']));
    expect(shown).not.toContain('beamFile');
    expect(shown).not.toContain('jobManagerInstanceType');
    expect(toJsonPatch({ options: JAVA }, { options: editor.toOptions(editor.values) })).toEqual([]);
    expect(editor.unedited).toEqual([]);
  });

  it('un job Python se relit avec son langage et son point d’entrée (Résumé)', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(PYTHON);
    expect(editor.values).toMatchObject({
      beamLanguage: 'python',
      beamEntryPoint: 'module',
      beamModule: 'pipelines.comptage',
    });
    const shown = shownFields(PYTHON);
    expect(shown).toEqual(
      expect.arrayContaining(['beamLanguage', 'beamEntryPoint', 'beamModule', 'jobManagerInstanceType']),
    );
    for (const name of ['mainLibrary', 'mainClassName', 'properties', 'beamFile'])
      expect(shown).not.toContain(name);
    expect(toJsonPatch({ options: PYTHON }, { options: editor.toOptions(editor.values) })).toEqual([]);
  });

  it('passer de Java à Python retire le jar, la classe et les -D, et ajoute `language` et `file`', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(JAVA);
    const values = {
      ...editor.values,
      beamLanguage: 'python',
      beamEntryPoint: 'file',
      beamFile: 'comptage.py',
    };
    expect(editor.schema.safeParse(values).success).toBe(true);
    const patch = toJsonPatch({ options: JAVA }, { options: editor.toOptions(values) });
    expect(patch).toEqual(
      expect.arrayContaining([
        { op: 'remove', path: '/options/main_library' },
        { op: 'remove', path: '/options/main_class_name' },
        { op: 'remove', path: '/options/properties' },
        { op: 'add', path: '/options/language', value: 'python' },
        { op: 'add', path: '/options/file', value: 'comptage.py' },
      ]),
    );
    // Le JobManager écrit par une console d'avant, masqué avant comme après, ne bouge pas.
    expect(patch.map((op) => op.path)).not.toContain('/options/job_manager_instance_type');
    expect(patch).toHaveLength(5);
  });

  it('passer de Python à Java retire `language` et `module` et émet le jar choisi', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(PYTHON);
    const after = editor.toOptions({
      ...editor.values,
      beamLanguage: 'java',
      mainLibrary: 'libs/pipeline.jar',
    });
    expect(after).not.toHaveProperty('language');
    expect(after).not.toHaveProperty('module');
    expect(after).toMatchObject({
      main_library: { type: 'file', key: 'libs/pipeline.jar' },
      runner: 'flink',
    });
  });
});
