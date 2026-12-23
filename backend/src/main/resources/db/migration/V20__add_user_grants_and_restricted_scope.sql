ALTER TABLE resource_visibility_grants
    DROP CONSTRAINT ck_resource_visibility_grants_target_type,
    ADD CONSTRAINT ck_resource_visibility_grants_target_type
        CHECK (target_type IN ('department', 'role', 'user'));

ALTER TABLE subagents
    DROP CONSTRAINT ck_subagents_visibility_scope,
    DROP CONSTRAINT ck_subagents_owner_department_scope,
    ADD CONSTRAINT ck_subagents_visibility_scope
        CHECK (visibility_scope IN ('company', 'department', 'restricted')),
    ADD CONSTRAINT ck_subagents_owner_department_scope CHECK (
        (visibility_scope IN ('company', 'restricted') AND owner_department_id IS NULL)
        OR (visibility_scope = 'department' AND owner_department_id IS NOT NULL)
    );

ALTER TABLE mcp_servers
    DROP CONSTRAINT ck_mcp_servers_visibility_scope,
    DROP CONSTRAINT ck_mcp_servers_owner_department_scope,
    ADD CONSTRAINT ck_mcp_servers_visibility_scope
        CHECK (visibility_scope IN ('company', 'department', 'restricted')),
    ADD CONSTRAINT ck_mcp_servers_owner_department_scope CHECK (
        (visibility_scope IN ('company', 'restricted') AND owner_department_id IS NULL)
        OR (visibility_scope = 'department' AND owner_department_id IS NOT NULL)
    );

ALTER TABLE skills
    DROP CONSTRAINT ck_skills_visibility_scope,
    DROP CONSTRAINT ck_skills_owner_scope,
    ADD CONSTRAINT ck_skills_visibility_scope
        CHECK (visibility_scope IN ('company', 'department', 'personal', 'restricted')),
    ADD CONSTRAINT ck_skills_owner_scope CHECK (
        (visibility_scope = 'company' AND owner_id IS NULL AND owner_department_id IS NULL AND deleted_at IS NULL)
        OR (visibility_scope = 'restricted' AND owner_id IS NULL AND owner_department_id IS NULL)
        OR (visibility_scope = 'department' AND owner_id IS NULL AND owner_department_id IS NOT NULL)
        OR (visibility_scope = 'personal' AND owner_id IS NOT NULL AND owner_department_id IS NULL)
    );

CREATE UNIQUE INDEX uq_skills_restricted_slug
    ON skills (slug)
    WHERE visibility_scope = 'restricted' AND deleted_at IS NULL;

ALTER TABLE knowledge_bases
    DROP CONSTRAINT ck_knowledge_bases_visibility_scope,
    DROP CONSTRAINT ck_knowledge_bases_owner_department_scope,
    ADD CONSTRAINT ck_knowledge_bases_visibility_scope
        CHECK (visibility_scope IN ('company', 'department', 'personal', 'restricted')),
    ADD CONSTRAINT ck_knowledge_bases_owner_department_scope CHECK (
        (visibility_scope = 'department' AND owner_department_id IS NOT NULL)
        OR (visibility_scope IN ('company', 'personal', 'restricted') AND owner_department_id IS NULL)
    );
