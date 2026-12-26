package com.athena.eval.service;

import com.athena.org.entity.UserEntity;
import com.athena.org.service.UserLookupService;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import org.springframework.http.HttpStatus;

/**
 * 评测模块统一权限校验：仅允许超级管理员访问与操作，并校验扮演账号有效性。
 */
public final class EvalAuthHelper {

    private EvalAuthHelper() {
    }

    public static String requireSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
        }
        if (actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "super_admin_required");
        }
        return actor.user().id();
    }

    public static void validateRunAsUser(UserLookupService userLookupService, String runAsUserId) {
        if (runAsUserId == null) {
            return;
        }
        UserEntity user = userLookupService.findById(runAsUserId);
        if (user == null || user.getDeletedAt() != null || user.getStatus() != UserStatus.ACTIVE) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_as_user_invalid");
        }
    }
}
