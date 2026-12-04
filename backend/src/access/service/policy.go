package access

import "strings"

// ParseDepartmentPathIDs 从规范物化路径 /<root_id>/.../<self_id>/ 解析去重后的全部部门 ID。
func ParseDepartmentPathIDs(path string) []string {
	if path == "" {
		return nil
	}
	parts := strings.Split(path, "/")
	seen := make(map[string]struct{}, len(parts))
	out := make([]string, 0, len(parts))
	for _, seg := range parts {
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
//
// 权限边界：
// 1. 停用或不存在用户一律拒绝；
// 2. personal 仅 owner 本人可读，超级管理员亦不可越权查看他人私有资产；
// 3. company 对全体活跃登录用户开放；
// 4. department 按 super_admin、管辖该归属部门的 dept_admin、或命中有效 grants 放行。
func EvaluateCanRead(
	snapshot *UserAccessSnapshot,
	target ResourceAccessTarget,
	grants []VisibilityGrant,
	activeGrantDeptIDs map[string]struct{},
) bool {
	if snapshot == nil || !snapshot.IsActive {
		return false
	}

	if target.VisibilityScope == VisibilityPersonal {
		return target.OwnerID != nil && *target.OwnerID == snapshot.UserID
	}

	if target.VisibilityScope == VisibilityCompany {
		return true
	}

	if snapshot.Role == "super_admin" {
		return true
	}
	if snapshot.Role == "dept_admin" && target.OwnerDepartmentID != nil {
		if _, ok := snapshot.ManagedDepartmentIDs[*target.OwnerDepartmentID]; ok {
			return true
		}
	}

	for _, grant := range grants {
		switch grant.TargetType {
		case GrantTargetDepartment:
			if _, active := activeGrantDeptIDs[grant.TargetID]; !active {
				continue
			}
			if grant.IncludeSubdepartments {
				if _, ok := snapshot.AncestorDepartmentIDs[grant.TargetID]; ok {
					return true
				}
			} else {
				if _, ok := snapshot.DirectDepartmentIDs[grant.TargetID]; ok {
					return true
				}
			}
		case GrantTargetRole:
			if grant.TargetID == snapshot.Role {
				return true
			}
		}
	}
	return false
}

// EvaluateCanManage 判定指定用户是否拥有目标资源的创建/写/管理权限。
func EvaluateCanManage(
	snapshot *UserAccessSnapshot,
	resourceType ResourceType,
	scope VisibilityScope,
	ownerID *string,
	ownerDepartmentID *string,
) bool {
	if snapshot == nil || !snapshot.IsActive {
		return false
	}

	if scope == VisibilityPersonal {
		if !IsPersonalCapable(resourceType) {
			return false
		}
		return ownerID != nil && *ownerID == snapshot.UserID
	}

	if scope == VisibilityCompany {
		return snapshot.Role == "super_admin"
	}

	if snapshot.Role == "super_admin" {
		return true
	}
	if snapshot.Role == "dept_admin" && IsDeptAdminManageable(resourceType) && ownerDepartmentID != nil {
		_, ok := snapshot.ManagedDepartmentIDs[*ownerDepartmentID]
		return ok
	}
	return false
}
