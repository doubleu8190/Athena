package access

import (
	accessentity "athena-golang/src/access/entity"
	orgentity "athena-golang/src/org/entity"
	"context"
	"net/http"
	"strings"

	"athena-golang/src/common"
	"gorm.io/gorm"
)

// AccessPolicyService 基于数据库实时组织树与资源授权表提供统一读写鉴权与配置校验。
type AccessPolicyService struct {
	db *gorm.DB
}

// NewAccessPolicyService 创建权限策略服务。
func NewAccessPolicyService(db *gorm.DB) *AccessPolicyService {
	return &AccessPolicyService{db: db}
}

// GetUserSnapshot 实时读取用户的角色、启用状态、活跃祖先部门与管辖子树。
func (s *AccessPolicyService) GetUserSnapshot(ctx context.Context, userID string) (*UserAccessSnapshot, error) {
	uid := strings.TrimSpace(userID)
	if uid == "" || s.db == nil {
		return nil, nil
	}

	var user orgentity.User
	err := s.db.WithContext(ctx).
		Select("id", "role", "status", "deleted_time").
		Where("id = ? AND deleted_time IS NULL", uid).
		First(&user).Error
	if err != nil {
		if err == gorm.ErrRecordNotFound {
			return nil, nil
		}
		return nil, err
	}

	snap := &UserAccessSnapshot{
		UserID:                user.ID,
		Role:                  user.Role,
		IsActive:              user.Status == "active",
		DirectDepartmentIDs:   make(map[string]struct{}),
		AncestorDepartmentIDs: make(map[string]struct{}),
		ManagedDepartmentIDs:  make(map[string]struct{}),
	}
	if !snap.IsActive {
		return snap, nil
	}

	// 查询用户直属活跃部门及其物化路径，解析完整祖先链。
	var directDepts []orgentity.Department
	if err := s.db.WithContext(ctx).
		Table("departments").
		Select("departments.id", "departments.path").
		Joins("JOIN user_departments ON user_departments.department_id = departments.id").
		Where("user_departments.user_id = ? AND departments.status = 'active'", uid).
		Find(&directDepts).Error; err != nil {
		return nil, err
	}
	for _, d := range directDepts {
		snap.DirectDepartmentIDs[d.ID] = struct{}{}
		for _, ancID := range ParseDepartmentPathIDs(d.Path) {
			snap.AncestorDepartmentIDs[ancID] = struct{}{}
		}
	}

	// 若为部门管理员，实时展开 dept_admin_scopes 管辖的活跃部门子树。
	if user.Role == "dept_admin" {
		var scopes []struct {
			DepartmentID          string `gorm:"column:department_id"`
			IncludeSubdepartments bool   `gorm:"column:include_subdepartments"`
			Path                  string `gorm:"column:path"`
		}
		if err := s.db.WithContext(ctx).
			Table("dept_admin_scopes").
			Select("dept_admin_scopes.department_id", "dept_admin_scopes.include_subdepartments", "departments.path").
			Joins("JOIN departments ON departments.id = dept_admin_scopes.department_id").
			Where("dept_admin_scopes.user_id = ? AND departments.status = 'active'", uid).
			Find(&scopes).Error; err != nil {
			return nil, err
		}
		for _, sc := range scopes {
			snap.ManagedDepartmentIDs[sc.DepartmentID] = struct{}{}
			if sc.IncludeSubdepartments && sc.Path != "" {
				var childIDs []string
				if err := s.db.WithContext(ctx).
					Model(&orgentity.Department{}).
					Where("status = 'active' AND path LIKE ?", sc.Path+"%").
					Pluck("id", &childIDs).Error; err != nil {
					return nil, err
				}
				for _, cid := range childIDs {
					snap.ManagedDepartmentIDs[cid] = struct{}{}
				}
			}
		}
	}

	return snap, nil
}

// CanReadTarget 已知资源归属元数据时实时判定读权限。
func (s *AccessPolicyService) CanReadTarget(ctx context.Context, userID string, target ResourceAccessTarget, snap *UserAccessSnapshot) (bool, error) {
	if snap == nil {
		var err error
		snap, err = s.GetUserSnapshot(ctx, userID)
		if err != nil {
			return false, err
		}
	}
	if snap == nil || !snap.IsActive {
		return false, nil
	}
	if target.VisibilityScope != VisibilityDepartment {
		return EvaluateCanRead(snap, target, nil, nil), nil
	}

	grants, activeDeptIDs, err := s.loadGrantsForResource(ctx, target.ResourceType, target.ResourceID)
	if err != nil {
		return false, err
	}
	return EvaluateCanRead(snap, target, grants, activeDeptIDs), nil
}

// CanManageResource 实时判定用户是否拥有指定已有资源的写/管理权限。
func (s *AccessPolicyService) CanManageResource(ctx context.Context, userID string, target ResourceAccessTarget, snap *UserAccessSnapshot) (bool, error) {
	if snap == nil {
		var err error
		snap, err = s.GetUserSnapshot(ctx, userID)
		if err != nil {
			return false, err
		}
	}
	return EvaluateCanManage(snap, target.ResourceType, target.VisibilityScope, target.OwnerID, target.OwnerDepartmentID), nil
}

// ValidateAndNormalizeVisibility 校验三层可见性配置、部门有效性及授权目标白名单。
func (s *AccessPolicyService) ValidateAndNormalizeVisibility(
	ctx context.Context,
	resourceType ResourceType,
	scope VisibilityScope,
	ownerDepartmentID *string,
	grants []VisibilityGrantInput,
) (*string, []VisibilityGrantInput, error) {
	switch scope {
	case VisibilityPersonal:
		if !IsPersonalCapable(resourceType) {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_scope")
		}
		if ownerDepartmentID != nil && strings.TrimSpace(*ownerDepartmentID) != "" {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_config")
		}
		if len(grants) > 0 {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_config")
		}
		return nil, nil, nil
	case VisibilityCompany:
		if ownerDepartmentID != nil && strings.TrimSpace(*ownerDepartmentID) != "" {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_config")
		}
		if len(grants) > 0 {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_config")
		}
		return nil, nil, nil
	case VisibilityDepartment:
		if ownerDepartmentID == nil || strings.TrimSpace(*ownerDepartmentID) == "" {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "owner_department_required")
		}
		deptID := strings.TrimSpace(*ownerDepartmentID)
		var count int64
		if err := s.db.WithContext(ctx).
			Model(&orgentity.Department{}).
			Where("id = ? AND status = 'active'", deptID).
			Count(&count).Error; err != nil {
			return nil, nil, err
		}
		if count == 0 {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "department_not_found")
		}
		normalizedGrants, err := s.normalizeGrants(ctx, grants)
		if err != nil {
			return nil, nil, err
		}
		return &deptID, normalizedGrants, nil
	default:
		return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_scope")
	}
}

// ReplaceResourceGrants 在事务内全量替换指定资源的可见性授权记录。
func (s *AccessPolicyService) ReplaceResourceGrants(
	ctx context.Context,
	tx *gorm.DB,
	resourceType ResourceType,
	resourceID string,
	grants []VisibilityGrantInput,
) error {
	db := s.db
	if tx != nil {
		db = tx
	}
	if err := db.WithContext(ctx).
		Where("resource_type = ? AND resource_id = ?", string(resourceType), resourceID).
		Delete(&accessentity.ResourceVisibilityGrant{}).Error; err != nil {
		return err
	}
	if len(grants) == 0 {
		return nil
	}
	now := common.NowUTC()
	rows := make([]accessentity.ResourceVisibilityGrant, 0, len(grants))
	for _, g := range grants {
		rows = append(rows, accessentity.ResourceVisibilityGrant{
			ID:                    common.NewID("rvg"),
			ResourceType:          string(resourceType),
			ResourceID:            resourceID,
			TargetType:            string(g.TargetType),
			TargetID:              g.TargetID,
			IncludeSubdepartments: g.IncludeSubdepartments,
			CreatedAt:             now,
		})
	}
	return db.WithContext(ctx).Create(&rows).Error
}

func (s *AccessPolicyService) normalizeGrants(ctx context.Context, grants []VisibilityGrantInput) ([]VisibilityGrantInput, error) {
	if len(grants) == 0 {
		return nil, nil
	}
	seen := make(map[string]struct{}, len(grants))
	deptIDs := make([]string, 0)
	out := make([]VisibilityGrantInput, 0, len(grants))
	for _, g := range grants {
		tid := strings.TrimSpace(g.TargetID)
		if tid == "" {
			return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_grant")
		}
		switch g.TargetType {
		case GrantTargetDepartment:
			deptIDs = append(deptIDs, tid)
		case GrantTargetRole:
			if tid != "super_admin" && tid != "dept_admin" && tid != "member" {
				return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_grant")
			}
		default:
			return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_grant")
		}
		key := string(g.TargetType) + ":" + tid
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		out = append(out, VisibilityGrantInput{
			TargetType:            g.TargetType,
			TargetID:              tid,
			IncludeSubdepartments: g.IncludeSubdepartments,
		})
	}
	if len(deptIDs) > 0 {
		var activeIDs []string
		if err := s.db.WithContext(ctx).
			Model(&orgentity.Department{}).
			Where("id IN ? AND status = 'active'", deptIDs).
			Pluck("id", &activeIDs).Error; err != nil {
			return nil, err
		}
		activeSet := make(map[string]struct{}, len(activeIDs))
		for _, id := range activeIDs {
			activeSet[id] = struct{}{}
		}
		for _, id := range deptIDs {
			if _, ok := activeSet[id]; !ok {
				return nil, common.NewDomainError(http.StatusUnprocessableEntity, "department_not_found")
			}
		}
	}
	return out, nil
}

func (s *AccessPolicyService) loadGrantsForResource(ctx context.Context, rt ResourceType, resourceID string) ([]VisibilityGrant, map[string]struct{}, error) {
	var rows []accessentity.ResourceVisibilityGrant
	if err := s.db.WithContext(ctx).
		Where("resource_type = ? AND resource_id = ?", string(rt), resourceID).
		Find(&rows).Error; err != nil {
		return nil, nil, err
	}
	grants := make([]VisibilityGrant, 0, len(rows))
	deptIDs := make([]string, 0)
	for _, r := range rows {
		grants = append(grants, VisibilityGrant{
			ID:                    r.ID,
			ResourceType:          ResourceType(r.ResourceType),
			ResourceID:            r.ResourceID,
			TargetType:            GrantTargetType(r.TargetType),
			TargetID:              r.TargetID,
			IncludeSubdepartments: r.IncludeSubdepartments,
			CreatedAt:             r.CreatedAt,
		})
		if r.TargetType == string(GrantTargetDepartment) {
			deptIDs = append(deptIDs, r.TargetID)
		}
	}
	activeDeptIDs := make(map[string]struct{})
	if len(deptIDs) > 0 {
		var ids []string
		if err := s.db.WithContext(ctx).
			Model(&orgentity.Department{}).
			Where("id IN ? AND status = 'active'", deptIDs).
			Pluck("id", &ids).Error; err != nil {
			return nil, nil, err
		}
		for _, id := range ids {
			activeDeptIDs[id] = struct{}{}
		}
	}
	return grants, activeDeptIDs, nil
}
