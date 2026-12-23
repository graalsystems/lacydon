-- Correction of the role catalog on an ALREADY seeded database.
--
-- The fixes to `backend/iam/.../db/changelog/data/*/…-permission.csv` are not replayed:
-- their changesets carry a "the table is empty" preCondition (onFail=HALT), and replaying them
-- makes startup fail (measured on 2026-09-26: PreconditionFailedException). A NEW database
-- therefore receives the corrected data; an existing database needs this script, once.
--
--   docker exec -i graal-dev-postgres-1 psql -U graal -d graal < dev/seed/repair-catalog-roles.sql
--
-- The two defects it repairs, both inherited from the legacy and invisible to any test:
--
-- 1. TEN permission identifiers were DUPLICATED in the seed CSVs. `loadUpdateData` is
--    keyed on `id`: the second row OVERWRITES the first, silently. `Project Owner` thus lost
--    `/run/*` — hence "only a Tenant Administrator can start a job", and therefore act 4
--    of the demo (claire starts the job) and act 7 (the agent starts it) which both
--    fail. The `/catalog/*` permissions of the Tenant Privileged role went the same way.
--
-- 2. The catalog granted `/experience/*` where the code requires `/experiment/*`
--    (`CommonActions.EXPERIMENT`). So NO role gave the permission to create an experiment:
--    `select count(*) … like '%experiment%'` returned 0. That is act 6.
begin;

-- 1. the renaming experience -> experiment on the rows already loaded (BEFORE the insert,
--    otherwise both forms collide on (role_id, permission))
update s_iam.permission set permission = replace(permission, '/experience/', '/experiment/')
where permission like '/experience/%';


-- 2. the ten overwritten permissions, reinserted under free identifiers (range 02xx:
--    0111-0113 are already taken by the /catalog/* of the `graal` context)
insert into s_iam.permission (id, role_id, permission) values
  ('0000-0000-0000-0201', '0000-0000-0000-0004', '/run/*'),
  ('0000-0000-0000-0202', '0000-0000-0000-0044', '/experiment/*'),
  ('0000-0000-0000-0203', '0000-0000-0000-0045', '/experiment/read'),
  ('0000-0000-0000-0204', '0000-0000-0000-0045', '/experiment/admin'),
  ('0000-0000-0000-0205', '0000-0000-0000-0045', '/experiment/edit'),
  ('0000-0000-0000-0206', '0000-0000-0000-0046', '/experiment/read'),
  ('0000-0000-0000-0207', '0000-0000-0000-0002', '/experiment/*'),
  ('0000-0000-0000-0208', '0000-0000-0000-0044', '/catalog/*'),
  ('0000-0000-0000-0209', '0000-0000-0000-0045', '/catalog/read'),
  ('0000-0000-0000-020a', '0000-0000-0000-0045', '/catalog/admin')
-- The uniqueness constraint is on (role_id, permission), not on `id`: THAT is what must be
-- targeted, otherwise an already present pair aborts the whole transaction.
on conflict (role_id, permission) do nothing;

commit;

\echo '— Project Owner must now carry /run/*:'
select r.name, string_agg(p.permission, ' ' order by p.permission)
from s_iam.role r join s_iam.permission p on p.role_id = r.id
where r.id = '0000-0000-0000-0004' group by 1;
\echo '— and experiment permissions must exist:'
select count(*) from s_iam.permission where permission like '%experiment%';


-- ---------------------------------------------------------------------------------------------
-- 3. THE NINE MALFORMED ROLE IDENTIFIERS (added on 2026-09-26)
--
-- `CommonRoles` carried one zero too many on the nine "owner" roles of a resource:
-- `0000-0000-0000-00044` instead of `0000-0000-0000-0044`. The catalog format is
-- `0000-0000-0000-` + FOUR characters. These are exactly the nine roles assigned to the
-- CREATOR of a resource (`RbacService.assignForCurrentUser`), and there is NO
-- foreign key constraint from `role_assignment.role_id` to `role.id`: the row went into the database pointing
-- to a nonexistent role, without a word.
--
-- Consequence measured on 2026-09-26: `GET /projects/{id}/experiments/{id}/runs` returned an
-- **anonymous 500** (`NullPointerException: data`), because the `left join` of
-- `findPermissionsForPrincipalAndResource` emitted a row whose `permission` was NULL. Both
-- defects are fixed in the code; this block catches up the rows ALREADY written.
--
-- The code is fixed: a new database never has these rows. This block only serves databases where
-- someone has already created a bucket, a workflow, a flow, a workspace, a device, an
-- enrollment, a warehouse, an endpoint or an experiment.
begin;

-- Uniqueness is on (tenant_id, role_id, principal_id, principal_type, resource_id,
-- resource_type): if the corrected row already exists, the UPDATE would violate the constraint. So we
-- first delete the duplicates that would appear, then correct the rest.
with fixed as (
    select ra.id
    from s_iam.role_assignment ra
    where ra.role_id ~ '^0000-0000-0000-0{3}[0-9]{2}$'
      and exists (
        select 1 from s_iam.role_assignment other
        where other.tenant_id = ra.tenant_id
          and other.role_id = '0000-0000-0000-00' || right(ra.role_id, 2)
          and other.principal_id is not distinct from ra.principal_id
          and other.principal_type = ra.principal_type
          and other.resource_id is not distinct from ra.resource_id
          and other.resource_type = ra.resource_type
      )
)
delete from s_iam.role_assignment where id in (select id from fixed);

update s_iam.role_assignment
set role_id = '0000-0000-0000-00' || right(role_id, 2),
    updated = now()
where role_id ~ '^0000-0000-0000-0{3}[0-9]{2}$';

commit;

\echo '— no assignment may target a role absent from the catalog anymore:'
select ra.role_id, count(*) as assignments
from s_iam.role_assignment ra
left join s_iam.role r on r.id = ra.role_id
where r.id is null
group by 1;
