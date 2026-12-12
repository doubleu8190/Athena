package com.athena.skill.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.skill.enums.SkillRequestOperation;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.typehandler.SkillDependencyCheckTypeHandler;
import com.athena.skill.typehandler.SkillManifestTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;

/**
 * 技能不可变版本实体（对应 skill_versions 表）。
 */
@TableName(value = "skill_versions", autoResultMap = true)
public class SkillVersionEntity {

    @TableId
    private String id;

    private String skillId;
    private Integer ordinal;
    private String label;
    private String guide;

    @TableField(typeHandler = SkillManifestTypeHandler.class)
    private SkillManifest manifest;

    private String objectKey;
    private String packageSha256;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> dependencyRequirements;

    @TableField(typeHandler = SkillDependencyCheckTypeHandler.class)
    private SkillDependencyCheckResponse dependencyCheck;

    private String createdBy;
    private SkillRequestOperation requestOperation;
    private String idempotencyKey;
    private String requestFingerprint;
    private String requestTargetSkillId;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSkillId() {
        return skillId;
    }

    public void setSkillId(String skillId) {
        this.skillId = skillId;
    }

    public Integer getOrdinal() {
        return ordinal;
    }

    public void setOrdinal(Integer ordinal) {
        this.ordinal = ordinal;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public String getGuide() {
        return guide;
    }

    public void setGuide(String guide) {
        this.guide = guide;
    }

    public SkillManifest getManifest() {
        return manifest;
    }

    public void setManifest(SkillManifest manifest) {
        this.manifest = manifest;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public String getPackageSha256() {
        return packageSha256;
    }

    public void setPackageSha256(String packageSha256) {
        this.packageSha256 = packageSha256;
    }

    public List<String> getDependencyRequirements() {
        return dependencyRequirements;
    }

    public void setDependencyRequirements(List<String> dependencyRequirements) {
        this.dependencyRequirements = dependencyRequirements;
    }

    public SkillDependencyCheckResponse getDependencyCheck() {
        return dependencyCheck;
    }

    public void setDependencyCheck(SkillDependencyCheckResponse dependencyCheck) {
        this.dependencyCheck = dependencyCheck;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public SkillRequestOperation getRequestOperation() {
        return requestOperation;
    }

    public void setRequestOperation(SkillRequestOperation requestOperation) {
        this.requestOperation = requestOperation;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public void setRequestFingerprint(String requestFingerprint) {
        this.requestFingerprint = requestFingerprint;
    }

    public String getRequestTargetSkillId() {
        return requestTargetSkillId;
    }

    public void setRequestTargetSkillId(String requestTargetSkillId) {
        this.requestTargetSkillId = requestTargetSkillId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
