package com.athena.project.event;

/**
 * 项目软删除领域事件：在项目删除事务内发布，供监听方同步执行事务内清理与提交后异步回收。
 */
public record ProjectDeletedEvent(String ownerId, String projectId) {}
