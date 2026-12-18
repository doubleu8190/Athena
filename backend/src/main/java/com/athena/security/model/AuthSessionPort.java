package com.athena.security.model;

import java.time.Instant;
import java.util.Collection;

/**
 * 认证会话状态校验与批量吊销端口，由认证模块实现并供组织架构等服务调用。
 */
public interface AuthSessionPort {

    /**
     * 判断指定用户的会话在给定时刻是否仍处于未撤销且未过期的活跃状态。
     */
    boolean isSessionActive(String userId, String sessionId, Instant now);

    /**
     * 批量吊销指定用户的全部未撤销会话，返回被吊销的会话数。
     */
    int revokeAllByUserId(String userId, Instant now);

    /**
     * 批量吊销指定一批用户的全部未撤销会话，返回被吊销的会话总数。
     */
    default int revokeAllByUserIds(Collection<String> userIds, Instant now) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (String userId : userIds) {
            if (userId != null) {
                total += revokeAllByUserId(userId, now);
            }
        }
        return total;
    }
}
