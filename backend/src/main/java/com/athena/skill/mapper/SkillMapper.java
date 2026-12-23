package com.athena.skill.mapper;

import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.skill.entity.SkillEntity;

/**
 * 技能主表 Mapper。
 */
@Mapper
public interface SkillMapper extends BaseMapper<SkillEntity> {

    @Select("SELECT * FROM skills WHERE id = #{id} FOR UPDATE")
    SkillEntity selectByIdForUpdate(@Param("id") String id);

    /**
     * 按统一权限引擎的可读条件查询已启用且未删除的技能。
     */
    @Select("""
            <script>
            SELECT *
            FROM skills
            WHERE enabled = true
              AND deleted_at IS NULL
              AND (
                visibility_scope = 'company'
                OR (visibility_scope = 'personal' AND owner_id = #{criteria.userId})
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
                      WHERE g.resource_type = 'skill'
                        AND g.resource_id = skills.id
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
                    WHERE g.resource_type = 'skill'
                      AND g.resource_id = skills.id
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
            ORDER BY slug ASC, id ASC
            </script>
            """)
    List<SkillEntity> selectEnabledReadable(@Param("criteria") ReadableResourceCriteria criteria);

    /**
     * 按统一权限引擎的管理条件查询当前管理员可管理的公司级与部门级技能。
     */
    @Select("""
            <script>
            SELECT *
            FROM skills
            WHERE deleted_at IS NULL
              AND (
                <choose>
                  <when test="criteria.superAdmin">
                    visibility_scope IN ('company', 'department', 'restricted')
                  </when>
                  <otherwise>
                    visibility_scope = 'department'
                    <if test="criteria.deptAdmin and !criteria.managedDepartmentIds.isEmpty()">
                      AND owner_department_id IN
                      <foreach collection="criteria.managedDepartmentIds" item="managedDeptId"
                               open="(" separator="," close=")">
                        #{managedDeptId}
                      </foreach>
                    </if>
                    <if test="!criteria.deptAdmin or criteria.managedDepartmentIds.isEmpty()">
                      AND FALSE
                    </if>
                  </otherwise>
                </choose>
              )
            ORDER BY slug ASC, id ASC
            </script>
            """)
    List<SkillEntity> selectManageableAdmin(@Param("criteria") ReadableResourceCriteria criteria);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM skills
            WHERE deleted_at IS NULL
              AND (
                <choose>
                  <when test="criteria.superAdmin">
                    visibility_scope IN ('company', 'department', 'restricted')
                  </when>
                  <otherwise>
                    visibility_scope = 'department'
                    <if test="criteria.deptAdmin and !criteria.managedDepartmentIds.isEmpty()">
                      AND owner_department_id IN
                      <foreach collection="criteria.managedDepartmentIds" item="managedDeptId"
                               open="(" separator="," close=")">
                        #{managedDeptId}
                      </foreach>
                    </if>
                    <if test="!criteria.deptAdmin or criteria.managedDepartmentIds.isEmpty()">
                      AND FALSE
                    </if>
                  </otherwise>
                </choose>
              )
            </script>
            """)
    long countManageableAdmin(@Param("criteria") ReadableResourceCriteria criteria);

    @Select("""
            <script>
            SELECT *
            FROM skills
            WHERE deleted_at IS NULL
              AND (
                <choose>
                  <when test="criteria.superAdmin">
                    visibility_scope IN ('company', 'department', 'restricted')
                  </when>
                  <otherwise>
                    visibility_scope = 'department'
                    <if test="criteria.deptAdmin and !criteria.managedDepartmentIds.isEmpty()">
                      AND owner_department_id IN
                      <foreach collection="criteria.managedDepartmentIds" item="managedDeptId"
                               open="(" separator="," close=")">
                        #{managedDeptId}
                      </foreach>
                    </if>
                    <if test="!criteria.deptAdmin or criteria.managedDepartmentIds.isEmpty()">
                      AND FALSE
                    </if>
                  </otherwise>
                </choose>
              )
            ORDER BY slug ASC, id ASC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SkillEntity> selectManageableAdminPage(
            @Param("criteria") ReadableResourceCriteria criteria,
            @Param("limit") int limit,
            @Param("offset") long offset);
}
