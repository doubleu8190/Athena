package com.athena.systemprompt.entity;

import com.athena.systemprompt.enums.SystemPromptKind;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 系统提示词当前生效指针实体（对应 system_prompt_settings 表）。
 */
@TableName("system_prompt_settings")
public class SystemPromptSettingEntity {

    @TableId
    private SystemPromptKind kind;

    private String currentVersionId;

    public SystemPromptKind getKind() {
        return kind;
    }

    public void setKind(SystemPromptKind kind) {
        this.kind = kind;
    }

    public String getCurrentVersionId() {
        return currentVersionId;
    }

    public void setCurrentVersionId(String currentVersionId) {
        this.currentVersionId = currentVersionId;
    }
}
