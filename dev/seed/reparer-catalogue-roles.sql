-- Rectification du catalogue de rôles sur une base DÉJÀ seedée.
--
-- Les corrections de `backend/iam/.../db/changelog/data/*/…-permission.csv` ne se rejouent pas :
-- leurs changesets portent une preCondition « la table est vide » (onFail=HALT), et les rejouer
-- fait échouer le démarrage (mesuré le 2026-09-26 : PreconditionFailedException). Une base NEUVE
-- reçoit donc la donnée corrigée ; une base existante a besoin de ce script, une fois.
--
--   docker exec -i graal-dev-postgres-1 psql -U graal -d graal < dev/seed/reparer-catalogue-roles.sql
--
-- Les deux défauts qu'il répare, tous deux hérités du legacy et invisibles à tout test :
--
-- 1. DIX identifiants de permission étaient EN DOUBLE dans les CSV de seed. `loadUpdateData` est
--    clé sur `id` : la seconde ligne ÉCRASE la première, en silence. `Project Owner` perdait
--    ainsi `/run/*` — d'où « seul un Tenant Administrator peut lancer un job », et donc l'acte 4
--    de la démonstration (claire lance le job) et l'acte 7 (l'agent le lance) qui tombent tous
--    les deux. Les permissions `/catalog/*` du rôle Tenant Privileged y passaient aussi.
--
-- 2. Le catalogue accordait `/experience/*` là où le code exige `/experiment/*`
--    (`CommonActions.EXPERIMENT`). AUCUN rôle ne donnait donc le droit de créer une expérience :
--    `select count(*) … like '%experiment%'` rendait 0. C'est l'acte 6.
begin;

-- 1. le renommage experience -> experiment sur les lignes déjà chargées (AVANT l'insertion,
--    sinon les deux formes entrent en collision sur (role_id, permission))
update s_iam.permission set permission = replace(permission, '/experience/', '/experiment/')
where permission like '/experience/%';


-- 2. les dix permissions écrasées, réinsérées sous des identifiants libres (plage 02xx :
--    0111-0113 sont déjà pris par les /catalog/* du contexte `graal`)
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
-- La contrainte d'unicité porte sur (role_id, permission), pas sur `id` : c'est ELLE
-- qu'il faut viser, sinon un couple déjà présent avorte toute la transaction.
on conflict (role_id, permission) do nothing;

commit;

\echo '— Project Owner doit désormais porter /run/* :'
select r.name, string_agg(p.permission, ' ' order by p.permission)
from s_iam.role r join s_iam.permission p on p.role_id = r.id
where r.id = '0000-0000-0000-0004' group by 1;
\echo '— et il doit exister des permissions experiment :'
select count(*) from s_iam.permission where permission like '%experiment%';


-- ---------------------------------------------------------------------------------------------
-- 3. LES NEUF IDENTIFIANTS DE RÔLE MAL FORMÉS (ajouté le 2026-09-26)
--
-- `CommonRoles` portait un zéro de trop sur les neuf rôles « propriétaire » d'une ressource :
-- `0000-0000-0000-00044` au lieu de `0000-0000-0000-0044`. Le format du catalogue est
-- `0000-0000-0000-` + QUATRE caractères. Ce sont exactement les neuf rôles qu'on attribue au
-- CRÉATEUR d'une ressource (`RbacService.assignForCurrentUser`), et il n'y a AUCUNE contrainte de
-- clé étrangère de `role_assignment.role_id` vers `role.id` : la ligne partait en base vers un
-- rôle inexistant, sans un mot.
--
-- Conséquence mesurée le 2026-09-26 : `GET /projects/{id}/experiments/{id}/runs` rendait un
-- **500 anonyme** (`NullPointerException: data`), parce que le `left join` de
-- `findPermissionsForPrincipalAndResource` émettait une ligne dont `permission` était NULL. Les
-- deux défauts sont corrigés dans le code ; ce bloc rattrape les lignes DÉJÀ écrites.
--
-- Le code est corrigé : une base neuve n'a jamais ces lignes. Ce bloc ne sert qu'aux bases où
-- quelqu'un a déjà créé un bucket, un workflow, un flux, un espace de travail, un équipement, un
-- enrôlement, un entrepôt, un point de terminaison ou une expérience.
begin;

-- L'unicité porte sur (tenant_id, role_id, principal_id, principal_type, resource_id,
-- resource_type) : si la ligne corrigée existe déjà, l'UPDATE violerait la contrainte. On
-- supprime donc d'abord les doublons qui apparaîtraient, puis on corrige le reste.
with corrige as (
    select ra.id
    from s_iam.role_assignment ra
    where ra.role_id ~ '^0000-0000-0000-0{3}[0-9]{2}$'
      and exists (
        select 1 from s_iam.role_assignment autre
        where autre.tenant_id = ra.tenant_id
          and autre.role_id = '0000-0000-0000-00' || right(ra.role_id, 2)
          and autre.principal_id is not distinct from ra.principal_id
          and autre.principal_type = ra.principal_type
          and autre.resource_id is not distinct from ra.resource_id
          and autre.resource_type = ra.resource_type
      )
)
delete from s_iam.role_assignment where id in (select id from corrige);

update s_iam.role_assignment
set role_id = '0000-0000-0000-00' || right(role_id, 2),
    updated = now()
where role_id ~ '^0000-0000-0000-0{3}[0-9]{2}$';

commit;

\echo '— plus aucune affectation ne doit viser un rôle absent du catalogue :'
select ra.role_id, count(*) as affectations
from s_iam.role_assignment ra
left join s_iam.role r on r.id = ra.role_id
where r.id is null
group by 1;
