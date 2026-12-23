-- Debt 37 (control review of 2026-09-30, point 5): the low-code jobs and graphs stored BEFORE
-- fix/lowcode-definition may carry LITERAL S3 keys in their DAG.
--
-- READ ONLY: this script modifies nothing (read only transaction). It lists the objects to handle;
-- it does not fix them. The fix is NOT an SQL UPDATE, for two reasons:
--   1. a key that has been in clear in the database (and, before a049a0a2 / 1cedc8a5, in the logs and the
--      pod specs) is COMPROMISED: it must be ROTATED at the S3 provider, not only
--      removed from here;
--   2. the fixed DAG must go through the API (PATCH /jobs/{id} or /graphs/{id}), which checks it
--      (LOWCODE_LITERAL_CREDENTIALS, ${AWS_*} references).
--
-- Procedure, for each returned row (Vincent's action, on dev THEN prod):
--   a. identify the bucket designated by the DAG (options.bucket of the s3 connector);
--   b. rotate its keys (RGW: radosgw-admin key create/rm; MinIO/SeaweedFS: console), then
--      update the bucket's two secrets through the API;
--   c. PATCH /jobs/{id} (or /graphs/{id}): replace access_key/secret_key with ${AWS_ACCESS_KEY_ID}
--      and ${AWS_SECRET_ACCESS_KEY}, remove any literal endpoint;
--   d. rerun this script: 0 rows expected.
--
-- Usage: psql "$DATABASE_URL" -f backend/tools/lowcode/literal-keys.sql
begin read only;

select 'job' as object, j.id, j.project_id as portee, j.name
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
