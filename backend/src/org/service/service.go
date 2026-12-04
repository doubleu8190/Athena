package org

import (
	authentity "athena-golang/src/auth/entity"
	orgentity "athena-golang/src/org/entity"
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/auth/service"
	"athena-golang/src/common"
	"athena-golang/src/org/client"
)

// DeptAdminScopeInput 部门管理员管辖范围输入项。
type DeptAdminScopeInput struct {
	DepartmentID          string `json:"department_id"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

// DeptAdminScopeDetail 部门管理员已授权管辖范围详情。
type DeptAdminScopeDetail struct {
	DepartmentID          string `json:"department_id"`
	DepartmentName        string `json:"department_name"`
	DepartmentPath        string `json:"department_path"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

// OrgUserDetail 超管视角下的企业用户完整投影。
type OrgUserDetail struct {
	User                 orgentity.User
	Departments          []auth.UserDepartmentItem
	ManagedDepartments   []DeptAdminScopeDetail
	ManagedDepartmentIDs []string
}

// OrgUserFilter 组织用户列表筛选参数。
type OrgUserFilter struct {
	DepartmentID          string
	IncludeSubdepartments bool
	Role                  string
	Status                string
	Query                 string
	Page                  int
	PageSize              int
}

// OrgUserPage 分页用户结果。
type OrgUserPage struct {
	Items    []OrgUserDetail
	Total    int64
	Page     int
	PageSize int
}

// FeishuSyncSummary 飞书通讯录同步结果统计。
type FeishuSyncSummary struct {
	DepartmentsUpserted int       `json:"departments_upserted"`
	DepartmentsArchived int       `json:"departments_archived"`
	UsersUpserted       int       `json:"users_upserted"`
	UsersDisabled       int       `json:"users_disabled"`
	SessionsRevoked     int       `json:"sessions_revoked"`
	SyncedAt            time.Time `json:"synced_at"`
}

// OrgService 组织架构、用户分权与飞书通讯录同步服务。
type OrgService struct {
	db            *gorm.DB
	feishuClient  *feishu.Client
	feishuEnabled bool
}

// NewOrgService 创建组织管理服务。
func NewOrgService(db *gorm.DB, feishuClient *feishu.Client, feishuEnabled bool) *OrgService {
	return &OrgService{
		db:            db,
		feishuClient:  feishuClient,
		feishuEnabled: feishuEnabled,
	}
}

// requireActiveSuperAdmin 在数据库层复核操作者仍为活跃超级管理员。
func (s *OrgService) requireActiveSuperAdmin(ctx context.Context, tx *gorm.DB, actorID string) error {
	var u orgentity.User
	err := tx.WithContext(ctx).
		Select("id", "role", "status", "deleted_time").
		Where("id = ? AND deleted_time IS NULL", actorID).
		First(&u).Error
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return common.NewDomainError(http.StatusUnauthorized, "not_authenticated")
		}
		return err
	}
	if u.Status != "active" || u.Role != "super_admin" {
		return common.NewDomainError(http.StatusForbidden, "admin_required")
	}
	return nil
}

// ListDepartments 按 path、order_index 顺序返回部门树。
func (s *OrgService) ListDepartments(ctx context.Context, authCtx auth.AuthContext, includeArchived bool) ([]orgentity.Department, error) {
	if err := s.requireActiveSuperAdmin(ctx, s.db, authCtx.User.ID); err != nil {
		return nil, err
	}
	q := s.db.WithContext(ctx).Model(&orgentity.Department{})
	if !includeArchived {
		q = q.Where("status = 'active'")
	}
	var depts []orgentity.Department
	if err := q.Order("path ASC, order_index ASC, id ASC").Find(&depts).Error; err != nil {
		return nil, err
	}
	return depts, nil
}

// ListUsers 分页检索企业用户。
func (s *OrgService) ListUsers(ctx context.Context, authCtx auth.AuthContext, filter OrgUserFilter) (*OrgUserPage, error) {
	if err := s.requireActiveSuperAdmin(ctx, s.db, authCtx.User.ID); err != nil {
		return nil, err
	}
	if filter.Page < 1 {
		filter.Page = 1
	}
	if filter.PageSize < 1 || filter.PageSize > 100 {
		filter.PageSize = 20
	}

	q := s.db.WithContext(ctx).Model(&orgentity.User{}).Where("users.deleted_time IS NULL")
	if filter.Role != "" {
		q = q.Where("users.role = ?", filter.Role)
	}
	if filter.Status != "" {
		q = q.Where("users.status = ?", filter.Status)
	}
	if trimmedQ := strings.TrimSpace(filter.Query); trimmedQ != "" {
		like := "%" + trimmedQ + "%"
		q = q.Where("(users.display_name ILIKE ? OR users.email ILIKE ? OR users.employee_no ILIKE ?)", like, like, like)
	}
	if deptID := strings.TrimSpace(filter.DepartmentID); deptID != "" {
		if filter.IncludeSubdepartments {
			var dept orgentity.Department
			if err := s.db.WithContext(ctx).Select("path").First(&dept, "id = ?", deptID).Error; err != nil {
				if errors.Is(err, gorm.ErrRecordNotFound) {
					return &OrgUserPage{Items: []OrgUserDetail{}, Total: 0, Page: filter.Page, PageSize: filter.PageSize}, nil
				}
				return nil, err
			}
			q = q.Where("EXISTS (SELECT 1 FROM user_departments ud JOIN departments d ON d.id = ud.department_id WHERE ud.user_id = users.id AND d.status = 'active' AND d.path LIKE ?)", dept.Path+"%")
		} else {
			q = q.Where("EXISTS (SELECT 1 FROM user_departments ud WHERE ud.user_id = users.id AND ud.department_id = ?)", deptID)
		}
	}

	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, err
	}
	var users []orgentity.User
	offset := (filter.Page - 1) * filter.PageSize
	if err := q.Order("users.created_at ASC, users.id ASC").Offset(offset).Limit(filter.PageSize).Find(&users).Error; err != nil {
		return nil, err
	}

	items := make([]OrgUserDetail, 0, len(users))
	for _, u := range users {
		detail, err := s.buildOrgUserDetail(ctx, s.db, u)
		if err != nil {
			return nil, err
		}
		items = append(items, detail)
	}
	return &OrgUserPage{
		Items:    items,
		Total:    total,
		Page:     filter.Page,
		PageSize: filter.PageSize,
	}, nil
}

// UpdateUserRole 设置用户角色及部门管理范围，保护最后一位活跃超级管理员。
func (s *OrgService) UpdateUserRole(ctx context.Context, authCtx auth.AuthContext, targetUserID, role string, managedDepartments []DeptAdminScopeInput) (*OrgUserDetail, error) {
	if role != "super_admin" && role != "dept_admin" && role != "member" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_role")
	}
	if role != "dept_admin" && len(managedDepartments) > 0 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_dept_admin_scope")
	}

	var result OrgUserDetail
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := s.requireActiveSuperAdmin(ctx, tx, authCtx.User.ID); err != nil {
			return err
		}
		var target orgentity.User
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND deleted_time IS NULL", targetUserID).
			First(&target).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "user_not_found")
			}
			return err
		}

		// 若目标当前是活跃超管且被降级，检查是否还存在其他活跃超管。
		if target.Role == "super_admin" && target.Status == "active" && role != "super_admin" {
			var otherCount int64
			if err := tx.Model(&orgentity.User{}).
				Where("role = 'super_admin' AND status = 'active' AND deleted_time IS NULL AND id <> ?", target.ID).
				Count(&otherCount).Error; err != nil {
				return err
			}
			if otherCount == 0 {
				return common.NewDomainError(http.StatusConflict, "last_super_admin_protected")
			}
		}

		if role == "dept_admin" {
			seen := make(map[string]struct{}, len(managedDepartments))
			deptIDs := make([]string, 0, len(managedDepartments))
			for _, item := range managedDepartments {
				did := strings.TrimSpace(item.DepartmentID)
				if did == "" {
					return common.NewDomainError(http.StatusUnprocessableEntity, "invalid_dept_admin_scope")
				}
				if _, dup := seen[did]; !dup {
					seen[did] = struct{}{}
					deptIDs = append(deptIDs, did)
				}
			}
			if len(deptIDs) > 0 {
				var activeCount int64
				if err := tx.Model(&orgentity.Department{}).
					Where("id IN ? AND status = 'active'", deptIDs).
					Count(&activeCount).Error; err != nil {
					return err
				}
				if activeCount != int64(len(deptIDs)) {
					return common.NewDomainError(http.StatusUnprocessableEntity, "department_not_found")
				}
			}
		}

		now := common.NowUTC()
		if err := tx.Model(&target).Updates(map[string]any{
			"role":       role,
			"updated_at": now,
		}).Error; err != nil {
			return err
		}
		target.Role = role
		target.UpdatedAt = now

		if err := tx.Where("user_id = ?", target.ID).Delete(&orgentity.DeptAdminScope{}).Error; err != nil {
			return err
		}
		if role == "dept_admin" && len(managedDepartments) > 0 {
			seen := make(map[string]struct{}, len(managedDepartments))
			actorID := authCtx.User.ID
			for _, item := range managedDepartments {
				did := strings.TrimSpace(item.DepartmentID)
				if _, dup := seen[did]; dup {
					continue
				}
				seen[did] = struct{}{}
				row := orgentity.DeptAdminScope{
					UserID:                target.ID,
					DepartmentID:          did,
					IncludeSubdepartments: item.IncludeSubdepartments,
					GrantedBy:             &actorID,
					CreatedAt:             now,
				}
				if err := tx.Create(&row).Error; err != nil {
					return err
				}
			}
		}

		detail, err := s.buildOrgUserDetail(ctx, tx, target)
		if err != nil {
			return err
		}
		result = detail
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &result, nil
}

// UpdateUserStatus 启用或停用用户；停用时同事务吊销其全部活跃会话并保护最后一位活跃超管。
func (s *OrgService) UpdateUserStatus(ctx context.Context, authCtx auth.AuthContext, targetUserID, status string) (*OrgUserDetail, error) {
	if status != "active" && status != "disabled" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_user_status")
	}

	var result OrgUserDetail
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := s.requireActiveSuperAdmin(ctx, tx, authCtx.User.ID); err != nil {
			return err
		}
		var target orgentity.User
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND deleted_time IS NULL", targetUserID).
			First(&target).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "user_not_found")
			}
			return err
		}
		if target.Role == "super_admin" && target.Status == "active" && status != "active" {
			var otherCount int64
			if err := tx.Model(&orgentity.User{}).
				Where("role = 'super_admin' AND status = 'active' AND deleted_time IS NULL AND id <> ?", target.ID).
				Count(&otherCount).Error; err != nil {
				return err
			}
			if otherCount == 0 {
				return common.NewDomainError(http.StatusConflict, "last_super_admin_protected")
			}
		}

		now := common.NowUTC()
		if err := tx.Model(&target).Updates(map[string]any{
			"status":     status,
			"updated_at": now,
		}).Error; err != nil {
			return err
		}
		target.Status = status
		target.UpdatedAt = now

		if status == "disabled" {
			if err := tx.Model(&authentity.AuthSession{}).
				Where("user_id = ? AND revoked_time IS NULL", target.ID).
				Update("revoked_time", now).Error; err != nil {
				return err
			}
		}

		detail, err := s.buildOrgUserDetail(ctx, tx, target)
		if err != nil {
			return err
		}
		result = detail
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &result, nil
}

// SyncFeishuOrg 同步飞书通讯录组织树与员工账号。
func (s *OrgService) SyncFeishuOrg(ctx context.Context, authCtx *auth.AuthContext) (*FeishuSyncSummary, error) {
	if authCtx != nil {
		if err := s.requireActiveSuperAdmin(ctx, s.db, authCtx.User.ID); err != nil {
			return nil, err
		}
	}
	if !s.feishuEnabled || s.feishuClient == nil {
		return nil, common.NewDomainError(http.StatusConflict, "feishu_not_enabled")
	}

	remoteDepts, err := s.feishuClient.ListAllDepartments(ctx)
	if err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "feishu_sync_failed")
	}
	remoteUsers, err := s.feishuClient.ListAllUsers(ctx)
	if err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "feishu_sync_failed")
	}

	now := common.NowUTC()
	var summary FeishuSyncSummary
	summary.SyncedAt = now

	err = s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		// 1. 映射并检测部门树防环
		extToLocalID := make(map[string]string, len(remoteDepts))
		var existingDepts []orgentity.Department
		if err := tx.Find(&existingDepts).Error; err != nil {
			return err
		}
		for _, d := range existingDepts {
			extToLocalID[d.ExternalID] = d.ID
		}
		for _, rd := range remoteDepts {
			if _, ok := extToLocalID[rd.DepartmentID]; !ok {
				extToLocalID[rd.DepartmentID] = common.NewID("dept")
			}
		}

		deptByExt := make(map[string]feishu.Department, len(remoteDepts))
		for _, rd := range remoteDepts {
			deptByExt[rd.DepartmentID] = rd
		}

		buildPath := func(extID string) (string, error) {
			visited := make(map[string]struct{})
			chain := make([]string, 0)
			cur := extID
			for cur != "" {
				if _, seen := visited[cur]; seen {
					return "", common.NewDomainError(http.StatusUnprocessableEntity, "department_cycle_detected")
				}
				visited[cur] = struct{}{}
				localID, ok := extToLocalID[cur]
				if !ok {
					break
				}
				chain = append(chain, localID)
				rd, exists := deptByExt[cur]
				if !exists {
					break
				}
				cur = rd.ParentDepartmentID
			}
			// 反转 chain 拼接 /root/.../self/
			var b strings.Builder
			b.WriteByte('/')
			for i := len(chain) - 1; i >= 0; i-- {
				b.WriteString(chain[i])
				b.WriteByte('/')
			}
			return b.String(), nil
		}

		activeExtSet := make(map[string]struct{}, len(remoteDepts))
		for _, rd := range remoteDepts {
			activeExtSet[rd.DepartmentID] = struct{}{}
			localID := extToLocalID[rd.DepartmentID]
			path, err := buildPath(rd.DepartmentID)
			if err != nil {
				return err
			}
			var parentLocalID *string
			if rd.ParentDepartmentID != "" {
				if pid, ok := extToLocalID[rd.ParentDepartmentID]; ok {
					parentLocalID = &pid
				}
			}
			row := orgentity.Department{
				ID:         localID,
				ExternalID: rd.DepartmentID,
				ParentID:   parentLocalID,
				Name:       rd.Name,
				Path:       path,
				OrderIndex: rd.Order,
				Status:     "active",
				SyncedAt:   &now,
				CreatedAt:  now,
				UpdatedAt:  now,
			}
			if err := tx.Clauses(clause.OnConflict{
				Columns:   []clause.Column{{Name: "external_id"}},
				DoUpdates: clause.AssignmentColumns([]string{"parent_id", "name", "path", "order_index", "status", "synced_at", "updated_at"}),
			}).Create(&row).Error; err != nil {
				return err
			}
			summary.DepartmentsUpserted++
		}

		// 归档远端已不存在的非 mock 部门
		for _, d := range existingDepts {
			if strings.HasPrefix(d.ID, "dept_mock_") {
				continue
			}
			if _, ok := activeExtSet[d.ExternalID]; !ok && d.Status == "active" {
				if err := tx.Model(&orgentity.Department{}).Where("id = ?", d.ID).Updates(map[string]any{
					"status":     "archived",
					"updated_at": now,
				}).Error; err != nil {
					return err
				}
				summary.DepartmentsArchived++
			}
		}

		// 2. 同步飞书用户并处理离职停用
		seenUserKeys := make(map[string]struct{}, len(remoteUsers))
		for _, ru := range remoteUsers {
			key := ru.UnionID
			if key == "" {
				key = ru.OpenID
			}
			if key == "" {
				continue
			}
			seenUserKeys[key] = struct{}{}
			status := "disabled"
			if ru.StatusActive {
				status = "active"
			}

			var existing orgentity.User
			q := tx.Where("auth_provider = 'feishu' AND deleted_time IS NULL")
			if ru.UnionID != "" {
				q = q.Where("external_union_id = ?", ru.UnionID)
			} else {
				q = q.Where("external_open_id = ?", ru.OpenID)
			}
			err := q.First(&existing).Error
			if err != nil && !errors.Is(err, gorm.ErrRecordNotFound) {
				return err
			}

			var userID string
			if errors.Is(err, gorm.ErrRecordNotFound) {
				userID = common.NewID("usr")
				var emailPtr, dnPtr, empPtr, avPtr, jobPtr, uPtr, oPtr *string
				if ru.Email != "" {
					em := strings.ToLower(ru.Email)
					emailPtr = &em
				}
				if ru.Name != "" {
					dnPtr = &ru.Name
				}
				if ru.EmployeeNo != "" {
					empPtr = &ru.EmployeeNo
				}
				if ru.AvatarURL != "" {
					avPtr = &ru.AvatarURL
				}
				if ru.JobTitle != "" {
					jobPtr = &ru.JobTitle
				}
				if ru.UnionID != "" {
					uPtr = &ru.UnionID
				}
				if ru.OpenID != "" {
					oPtr = &ru.OpenID
				}
				row := orgentity.User{
					ID:              userID,
					Email:           emailPtr,
					DisplayName:     dnPtr,
					Status:          status,
					Role:            "member",
					AuthProvider:    "feishu",
					ExternalUnionID: uPtr,
					ExternalOpenID:  oPtr,
					EmployeeNo:      empPtr,
					AvatarURL:       avPtr,
					JobTitle:        jobPtr,
					LastSyncedAt:    &now,
					CreatedAt:       now,
					UpdatedAt:       now,
				}
				if err := tx.Create(&row).Error; err != nil {
					return err
				}
			} else {
				userID = existing.ID
				updates := map[string]any{
					"status":         status,
					"last_synced_at": now,
					"updated_at":     now,
				}
				if ru.Name != "" {
					updates["display_name"] = ru.Name
				}
				if ru.Email != "" {
					updates["email"] = strings.ToLower(ru.Email)
				}
				if ru.EmployeeNo != "" {
					updates["employee_no"] = ru.EmployeeNo
				}
				if ru.AvatarURL != "" {
					updates["avatar_url"] = ru.AvatarURL
				}
				if ru.JobTitle != "" {
					updates["job_title"] = ru.JobTitle
				}
				if err := tx.Model(&existing).Updates(updates).Error; err != nil {
					return err
				}
				if status == "disabled" {
					res := tx.Model(&authentity.AuthSession{}).
						Where("user_id = ? AND revoked_time IS NULL", userID).
						Update("revoked_time", now)
					if res.Error != nil {
						return res.Error
					}
					summary.SessionsRevoked += int(res.RowsAffected)
					summary.UsersDisabled++
				}
			}
			summary.UsersUpserted++

			if err := tx.Where("user_id = ?", userID).Delete(&orgentity.UserDepartment{}).Error; err != nil {
				return err
			}
			for i, extDeptID := range ru.DepartmentIDs {
				localDeptID, ok := extToLocalID[extDeptID]
				if !ok {
					continue
				}
				ud := orgentity.UserDepartment{
					UserID:       userID,
					DepartmentID: localDeptID,
					IsPrimary:    i == 0,
				}
				if err := tx.Create(&ud).Error; err != nil {
					return err
				}
			}
		}

		// 3. 远端已消失的飞书成员自动停用并吊销会话
		var localFeishuUsers []orgentity.User
		if err := tx.Where("auth_provider = 'feishu' AND status = 'active' AND deleted_time IS NULL").Find(&localFeishuUsers).Error; err != nil {
			return err
		}
		for _, lu := range localFeishuUsers {
			key := ""
			if lu.ExternalUnionID != nil && *lu.ExternalUnionID != "" {
				key = *lu.ExternalUnionID
			} else if lu.ExternalOpenID != nil {
				key = *lu.ExternalOpenID
			}
			if _, ok := seenUserKeys[key]; !ok {
				if err := tx.Model(&orgentity.User{}).Where("id = ?", lu.ID).Updates(map[string]any{
					"status":     "disabled",
					"updated_at": now,
				}).Error; err != nil {
					return err
				}
				res := tx.Model(&authentity.AuthSession{}).
					Where("user_id = ? AND revoked_time IS NULL", lu.ID).
					Update("revoked_time", now)
				if res.Error != nil {
					return res.Error
				}
				summary.SessionsRevoked += int(res.RowsAffected)
				summary.UsersDisabled++
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &summary, nil
}

func (s *OrgService) buildOrgUserDetail(ctx context.Context, tx *gorm.DB, user orgentity.User) (OrgUserDetail, error) {
	var depts []auth.UserDepartmentItem
	if err := tx.WithContext(ctx).
		Table("departments").
		Select("departments.id", "departments.name", "departments.path", "user_departments.is_primary").
		Joins("JOIN user_departments ON user_departments.department_id = departments.id").
		Where("user_departments.user_id = ? AND departments.status = 'active'", user.ID).
		Order("user_departments.is_primary DESC, departments.order_index ASC, departments.id ASC").
		Scan(&depts).Error; err != nil {
		return OrgUserDetail{}, err
	}
	if depts == nil {
		depts = []auth.UserDepartmentItem{}
	}

	var scopes []DeptAdminScopeDetail
	if err := tx.WithContext(ctx).
		Table("dept_admin_scopes").
		Select("dept_admin_scopes.department_id", "departments.name AS department_name", "departments.path AS department_path", "dept_admin_scopes.include_subdepartments").
		Joins("JOIN departments ON departments.id = dept_admin_scopes.department_id").
		Where("dept_admin_scopes.user_id = ? AND departments.status = 'active'", user.ID).
		Order("departments.path ASC").
		Scan(&scopes).Error; err != nil {
		return OrgUserDetail{}, err
	}
	if scopes == nil {
		scopes = []DeptAdminScopeDetail{}
	}

	managedIDs := make([]string, 0, len(scopes))
	for _, sc := range scopes {
		managedIDs = append(managedIDs, sc.DepartmentID)
	}
	return OrgUserDetail{
		User:                 user,
		Departments:          depts,
		ManagedDepartments:   scopes,
		ManagedDepartmentIDs: managedIDs,
	}, nil
}
