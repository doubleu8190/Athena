package com.athena.knowledge.mapper;

import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.knowledge.entity.KnowledgeBaseEntity;

/**
 * 知识库目录 Mapper（knowledge_bases）。
 */
@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseEntity> {

    /**
     * 加行锁查询未删除或全部知识库（用于更新/发布并发串行化）。
     */
    @Select("SELECT * FROM knowledge_bases WHERE id = #{id} FOR UPDATE")
    KnowledgeBaseEntity lockById(@Param("id") String id);

    /**
     * 加行锁查询未删除知识库。
     */
    @Select("SELECT * FROM knowledge_bases WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    KnowledgeBaseEntity lockActiveById(@Param("id") String id);

    /**
     * 按统一权限引擎的可读条件分页查询知识库。
     */
    @Select("""
            <script>
            SELECT *
            FROM knowledge_bases
            WHERE deleted_at IS NULL
              <if test="visibilityScope != null">
                AND visibility_scope = #{visibilityScope}
              </if>
              <if test="ownerDepartmentId != null">
                AND owner_department_id = #{ownerDepartmentId}
              </if>
              <if test="queryPattern != null">
                AND (name ILIKE #{queryPattern} ESCAPE '\\' OR COALESCE(description, '') ILIKE #{queryPattern} ESCAPE '\\')
              </if>
              AND (
                visibility_scope = 'company'
                OR (visibility_scope = 'personal' AND owner_id = #{criteria.userId})
                <if test="includeManageable and criteria.superAdmin">
                  OR visibility_scope = 'restricted'
                </if>
                OR (
                  visibility_scope = 'department'
                  AND (
                    <if test="criteria.superAdmin">TRUE OR</if>
                    <if test="criteria.deptAdmin and !criteria.managedDepartmentIds.isEmpty()">
                      owner_department_id IN
                      <foreach collection="criteria.managedDepartmentIds" item="managedDeptId"
                               open="(" separator="," close=")">
                        #{managedDeptId}
                      </foreach>
                      OR
                    </if>
                    EXISTS (
                      SELECT 1
                      FROM resource_visibility_grants g
                      WHERE g.resource_type = 'knowledge_base'
                        AND g.resource_id = knowledge_bases.id
                        AND (
                          (g.target_type = 'role' AND g.target_id = #{criteria.role})
                          OR (g.target_type = 'user' AND g.target_id = #{criteria.userId})
                          <if test="!criteria.ancestorDepartmentIds.isEmpty()">
                            OR (
                              g.target_type = 'department'
                              AND g.include_subdepartments = true
                              AND g.target_id IN
                              <foreach collection="criteria.ancestorDepartmentIds" item="ancestorDeptId"
                                       open="(" separator="," close=")">
                                #{ancestorDeptId}
                              </foreach>
                              AND EXISTS (
                                SELECT 1 FROM departments d
                                WHERE d.id = g.target_id AND d.status = 'active'
                              )
                            )
                          </if>
                          <if test="!criteria.directDepartmentIds.isEmpty()">
                            OR (
                              g.target_type = 'department'
                              AND g.include_subdepartments = false
                              AND g.target_id IN
                              <foreach collection="criteria.directDepartmentIds" item="directDeptId"
                                       open="(" separator="," close=")">
                                #{directDeptId}
                              </foreach>
                              AND EXISTS (
                                SELECT 1 FROM departments d
                                WHERE d.id = g.target_id AND d.status = 'active'
                              )
                            )
                          </if>
                        )
                    )
                  )
                )
                OR (
                  visibility_scope = 'restricted'
                  AND EXISTS (
                    SELECT 1
                    FROM resource_visibility_grants g
                    WHERE g.resource_type = 'knowledge_base'
                      AND g.resource_id = knowledge_bases.id
                      AND (
                        (g.target_type = 'role' AND g.target_id = #{criteria.role})
                        OR (g.target_type = 'user' AND g.target_id = #{criteria.userId})
                        <if test="!criteria.ancestorDepartmentIds.isEmpty()">
                          OR (
                            g.target_type = 'department'
                            AND g.include_subdepartments = true
                            AND g.target_id IN
                            <foreach collection="criteria.ancestorDepartmentIds" item="ancestorDeptId"
                                     open="(" separator="," close=")">
                              #{ancestorDeptId}
                            </foreach>
                            AND EXISTS (
                              SELECT 1 FROM departments d
                              WHERE d.id = g.target_id AND d.status = 'active'
                            )
                          )
                        </if>
                        <if test="!criteria.directDepartmentIds.isEmpty()">
                          OR (
                            g.target_type = 'department'
                            AND g.include_subdepartments = false
                            AND g.target_id IN
                            <foreach collection="criteria.directDepartmentIds" item="directDeptId"
                                     open="(" separator="," close=")">
                              #{directDeptId}
                            </foreach>
                            AND EXISTS (
                              SELECT 1 FROM departments d
                              WHERE d.id = g.target_id AND d.status = 'active'
                            )
                          )
                        </if>
                      )
                  )
                )
              )
            ORDER BY updated_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<KnowledgeBaseEntity> selectReadablePage(
            @Param("criteria") ReadableResourceCriteria criteria,
            @Param("visibilityScope") String visibilityScope,
            @Param("ownerDepartmentId") String ownerDepartmentId,
            @Param("includeManageable") boolean includeManageable,
            @Param("queryPattern") String queryPattern,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /**
     * 按统一权限引擎的可读条件统计符合条件的知识库总数。
     */
    @Select("""
            <script>
            SELECT COUNT(*)
            FROM knowledge_bases
            WHERE deleted_at IS NULL
              <if test="visibilityScope != null">
                AND visibility_scope = #{visibilityScope}
              </if>
              <if test="ownerDepartmentId != null">
                AND owner_department_id = #{ownerDepartmentId}
              </if>
              <if test="queryPattern != null">
                AND (name ILIKE #{queryPattern} ESCAPE '\\' OR COALESCE(description, '') ILIKE #{queryPattern} ESCAPE '\\')
              </if>
              AND (
                visibility_scope = 'company'
                OR (visibility_scope = 'personal' AND owner_id = #{criteria.userId})
                <if test="includeManageable and criteria.superAdmin">
                  OR visibility_scope = 'restricted'
                </if>
                OR (
                  visibility_scope = 'department'
                  AND (
                    <if test="criteria.superAdmin">TRUE OR</if>
                    <if test="criteria.deptAdmin and !criteria.managedDepartmentIds.isEmpty()">
                      owner_department_id IN
                      <foreach collection="criteria.managedDepartmentIds" item="managedDeptId"
                               open="(" separator="," close=")">
                        #{managedDeptId}
                      </foreach>
                      OR
                    </if>
                    EXISTS (
                      SELECT 1
                      FROM resource_visibility_grants g
                      WHERE g.resource_type = 'knowledge_base'
                        AND g.resource_id = knowledge_bases.id
                        AND (
                          (g.target_type = 'role' AND g.target_id = #{criteria.role})
                          OR (g.target_type = 'user' AND g.target_id = #{criteria.userId})
                          <if test="!criteria.ancestorDepartmentIds.isEmpty()">
                            OR (
                              g.target_type = 'department'
                              AND g.include_subdepartments = true
                              AND g.target_id IN
                              <foreach collection="criteria.ancestorDepartmentIds" item="ancestorDeptId"
                                       open="(" separator="," close=")">
                                #{ancestorDeptId}
                              </foreach>
                              AND EXISTS (
                                SELECT 1 FROM departments d
                                WHERE d.id = g.target_id AND d.status = 'active'
                              )
                            )
                          </if>
                          <if test="!criteria.directDepartmentIds.isEmpty()">
                            OR (
                              g.target_type = 'department'
                              AND g.include_subdepartments = false
                              AND g.target_id IN
                              <foreach collection="criteria.directDepartmentIds" item="directDeptId"
                                       open="(" separator="," close=")">
                                #{directDeptId}
                              </foreach>
                              AND EXISTS (
                                SELECT 1 FROM departments d
                                WHERE d.id = g.target_id AND d.status = 'active'
                              )
                            )
                          </if>
                        )
                    )
                  )
                )
                OR (
                  visibility_scope = 'restricted'
                  AND EXISTS (
                    SELECT 1
                    FROM resource_visibility_grants g
                    WHERE g.resource_type = 'knowledge_base'
                      AND g.resource_id = knowledge_bases.id
                      AND (
                        (g.target_type = 'role' AND g.target_id = #{criteria.role})
                        OR (g.target_type = 'user' AND g.target_id = #{criteria.userId})
                        <if test="!criteria.ancestorDepartmentIds.isEmpty()">
                          OR (
                            g.target_type = 'department'
                            AND g.include_subdepartments = true
                            AND g.target_id IN
                            <foreach collection="criteria.ancestorDepartmentIds" item="ancestorDeptId"
                                     open="(" separator="," close=")">
                              #{ancestorDeptId}
                            </foreach>
                            AND EXISTS (
                              SELECT 1 FROM departments d
                              WHERE d.id = g.target_id AND d.status = 'active'
                            )
                          )
                        </if>
                        <if test="!criteria.directDepartmentIds.isEmpty()">
                          OR (
                            g.target_type = 'department'
                            AND g.include_subdepartments = false
                            AND g.target_id IN
                            <foreach collection="criteria.directDepartmentIds" item="directDeptId"
                                     open="(" separator="," close=")">
                              #{directDeptId}
                            </foreach>
                            AND EXISTS (
                              SELECT 1 FROM departments d
                              WHERE d.id = g.target_id AND d.status = 'active'
                            )
                          )
                        </if>
                      )
                  )
                )
              )
            </script>
            """)
    long countReadable(
            @Param("criteria") ReadableResourceCriteria criteria,
            @Param("visibilityScope") String visibilityScope,
            @Param("ownerDepartmentId") String ownerDepartmentId,
            @Param("includeManageable") boolean includeManageable,
            @Param("queryPattern") String queryPattern);
}
