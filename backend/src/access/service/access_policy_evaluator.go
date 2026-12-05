package service

import (
	"strings"

	accmodel "athena-golang/src/access/model"
	secmodel "athena-golang/src/security/model"
)

// ParseDepartmentPathIDs 从规范物化路径 /<root_id>/.../<self_id>/ 解析去重后的全部部门 ID。
func ParseDepartmentPathIDs(path string) []string {
	if path == "" {
		return nil
	}
	seen := make(map[string]struct{})
	var out []string
	for _, seg := range strings.Split(path, "/") {
		if seg == "" {
			continue
		}
		if _, ok := seen[seg]; !ok {
			seen[seg] = struct{}{}
			out = append(out, seg)
		}
	}
	return out
}

// EvaluateCanRead 判定指定用户实时快照是否对目标资源拥有读权限。
func EvaluateCanRead(
	snapshot *accmodel.UserAccessSnapshot,
	target *accmodel.ResourceAccessTarget,
	grants []accmodel.VisibilityGrant,
	activeGrantDepartmentIDs map[string]bool,
) bool {
	if snapshot == nil || !snapshot.IsActive || target == nil {
		return false
	}
	if target.VisibilityScope == accmodel.VisibilityScopePersonal {
		return target.OwnerID != "" && target.OwnerID == snapshot.UserID
	}
	if target.VisibilityScope == accmodel.VisibilityScopeCompany {
		return true
	}
	if snapshot.Role == secmodel.UserRoleSuperAdmin {
		return true
	}
	if snapshot.Role == secmodel.UserRoleDeptAdmin &&
		target.OwnerDepartmentID != "" &&
		snapshot.ManagedDepartmentIDs[target.OwnerDepartmentID] {
		return true
	}
	for _, grant := range grants {
		if grant.TargetType == accmodel.GrantTargetTypeDepartment {
			if !activeGrantDepartmentIDs[grant.TargetID] {
				continue
			}
			if grant.IncludeSubdepartments {
				if snapshot.AncestorDepartmentIDs[grant.TargetID] {
					return true
				}
			} else {
				if snapshot.DirectDepartmentIDs[grant.TargetID] {
					return true
				}
			}
		} else if grant.TargetType == accmodel.GrantTargetTypeRole {
			if grant.TargetID == snapshot.Role.Value() {
				return true
			}
		}
	}
	return false
}

// EvaluateCanManage 判定指定用户是否拥有目标资源的创建/写/管理权限。
func EvaluateCanManage(
	snapshot *accmodel.UserAccessSnapshot,
	resourceType accmodel.ResourceType,
	visibilityScope accmodel.VisibilityScope,
	ownerID string,
	ownerDepartmentID string,
) bool {
	if snapshot == nil || !snapshot.IsActive {
		return false
	}
	if visibilityScope == accmodel.VisibilityScopePersonal {
		if !resourceType.SupportsPersonalScope() {
			return false
		}
		return ownerID != "" && ownerID == snapshot.UserID
	}
	if visibilityScope == accmodel.VisibilityScopeCompany {
		return snapshot.Role == secmodel.UserRoleSuperAdmin
	}
	if visibilityScope == accmodel.VisibilityScopeDepartment {
		if snapshot.Role == secmodel.UserRoleSuperAdmin {
			return true
		}
		if snapshot.Role == secmodel.UserRoleDeptAdmin && resourceType.IsDeptAdminManageable() {
			return ownerDepartmentID != "" && snapshot.ManagedDepartmentIDs[ownerDepartmentID]
		}
		return false
	}
	return false
}
