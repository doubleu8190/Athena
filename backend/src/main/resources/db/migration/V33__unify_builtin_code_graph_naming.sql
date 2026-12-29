-- 统一内置主对话图定义标识，合并 V25 种子记录 (athena-conversation) 与运行期引导记录 (athena_conversation)。
-- 保留 graph_versions.id = 'gv_athena_conversation_v1' 以兼容既有外键与持久化契约。
DO $$
DECLARE
    v_target_id CONSTANT VARCHAR(64) := 'grd_athena_conversation';
    v_target_slug CONSTANT VARCHAR(128) := 'athena_conversation';
    v_target_name CONSTANT VARCHAR(256) := 'Athena 主对话图';
    v_target_desc CONSTANT TEXT := '内置代码编排主对话图（只读快照）';
    v_legacy_slug CONSTANT VARCHAR(128) := 'athena-conversation';

    v_legacy_id VARCHAR(64);
    v_legacy_active_version_id VARCHAR(64);
    v_legacy_created_at TIMESTAMPTZ;
    v_existing_target_id VARCHAR(64);
    v_existing_target_active_version_id VARCHAR(64);
    v_base_version_no INTEGER;
BEGIN
    SELECT id, active_version_id, created_at
    INTO v_legacy_id, v_legacy_active_version_id, v_legacy_created_at
    FROM graph_definitions
    WHERE slug = v_legacy_slug;

    SELECT id, active_version_id
    INTO v_existing_target_id, v_existing_target_active_version_id
    FROM graph_definitions
    WHERE slug = v_target_slug;

    IF v_legacy_id IS NOT NULL AND v_existing_target_id IS NULL THEN
        UPDATE graph_definitions
        SET active_version_id = NULL,
            slug = 'athena-conversation-migrating'
        WHERE id = v_legacy_id;

        INSERT INTO graph_definitions (id, slug, name, description, kind, active_version_id, created_at, updated_at)
        VALUES (
            v_target_id,
            v_target_slug,
            v_target_name,
            v_target_desc,
            'CODE',
            NULL,
            COALESCE(v_legacy_created_at, NOW()),
            NOW()
        );

        UPDATE graph_versions
        SET graph_id = v_target_id
        WHERE graph_id = v_legacy_id;

        IF v_legacy_active_version_id IS NOT NULL THEN
            UPDATE graph_definitions
            SET active_version_id = v_legacy_active_version_id,
                updated_at = NOW()
            WHERE id = v_target_id;
        END IF;

        DELETE FROM graph_definitions WHERE id = v_legacy_id;

    ELSIF v_legacy_id IS NOT NULL AND v_existing_target_id IS NOT NULL THEN
        UPDATE graph_definitions
        SET active_version_id = NULL
        WHERE id = v_legacy_id;

        SELECT COALESCE(MAX(version_no), 0)
        INTO v_base_version_no
        FROM graph_versions
        WHERE graph_id = v_existing_target_id;

        WITH renumbered AS (
            SELECT id, v_base_version_no + ROW_NUMBER() OVER (ORDER BY version_no ASC, id ASC) AS new_version_no
            FROM graph_versions
            WHERE graph_id = v_legacy_id
        )
        UPDATE graph_versions gv
        SET graph_id = v_existing_target_id,
            version_no = renumbered.new_version_no
        FROM renumbered
        WHERE gv.id = renumbered.id;

        UPDATE graph_definitions
        SET name = v_target_name,
            description = v_target_desc,
            active_version_id = COALESCE(v_existing_target_active_version_id, v_legacy_active_version_id),
            updated_at = NOW()
        WHERE id = v_existing_target_id;

        DELETE FROM graph_definitions WHERE id = v_legacy_id;

    ELSIF v_existing_target_id IS NOT NULL THEN
        UPDATE graph_definitions
        SET name = v_target_name,
            description = v_target_desc,
            updated_at = NOW()
        WHERE id = v_existing_target_id;
    END IF;
END $$;
