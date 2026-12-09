-- Dette 37 (revue de controle du 2026-09-30, point 5) : les jobs et graphes low-code stockes AVANT
-- fix/lowcode-definition peuvent porter des cles S3 LITTERALES dans leur DAG.
--
-- LECTURE SEULE : ce script ne modifie rien (transaction read only). Il liste les objets a traiter ;
-- il ne les corrige pas. La correction n'est PAS un UPDATE SQL, pour deux raisons :
--   1. une cle qui a ete en clair en base (et, avant a049a0a2 / 1cedc8a5, dans les journaux et la
--      spec des pods) est COMPROMISE : il faut la faire TOURNER chez le fournisseur S3, pas seulement
--      la retirer d'ici ;
--   2. le DAG corrige doit passer par l'API (PATCH /jobs/{id} ou /graphs/{id}), qui le verifie
--      (LOWCODE_LITERAL_CREDENTIALS, references ${AWS_*}).
--
-- Procedure, pour chaque ligne rendue (action de Vincent, sur dev PUIS prod) :
--   a. identifier le bucket designe par le DAG (options.bucket du connecteur s3) ;
--   b. faire tourner ses cles (RGW : radosgw-admin key create/rm ; MinIO/SeaweedFS : console), puis
--      mettre a jour les deux secrets du bucket par l'API ;
--   c. PATCH /jobs/{id} (ou /graphs/{id}) : remplacer access_key/secret_key par ${AWS_ACCESS_KEY_ID}
--      et ${AWS_SECRET_ACCESS_KEY}, retirer tout endpoint litteral ;
--   d. relancer ce script : 0 ligne attendue.
--
-- Usage : psql "$DATABASE_URL" -f backend/tools/lowcode/cles-litterales.sql
begin read only;

select 'job' as objet, j.id, j.project_id as portee, j.name
from s_system.job j
where jsonb_path_exists(j.options::jsonb, '$.**.access_key ? (@ != "${AWS_ACCESS_KEY_ID}")')
   or jsonb_path_exists(j.options::jsonb, '$.**.secret_key ? (@ != "${AWS_SECRET_ACCESS_KEY}")')
union all
select 'graph', g.id, g.tenant_id, g.name
from s_system.graph g
where jsonb_path_exists(g.metadata::jsonb, '$.**.access_key ? (@ != "${AWS_ACCESS_KEY_ID}")')
   or jsonb_path_exists(g.metadata::jsonb, '$.**.secret_key ? (@ != "${AWS_SECRET_ACCESS_KEY}")')
order by 1, 3;

rollback;
