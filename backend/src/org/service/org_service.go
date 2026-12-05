package service

import (
	"sort"
	"strings"
	"time"

	authrepository "athena-golang/src/auth/repository"
	authmodel "athena-golang/src/auth/model"
	"athena-golang/src/common"
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgentity "athena-golang/src/org/entity"
	orgrepository "athena-golang/src/org/repository"
	orgmodel "athena-golang/src/org/model"
	secmodel "athena-golang/src/security/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const (
	MaxDepartmentDepth      = 64
	MaxDepartmentPathLength = 2048
	orgStatusActive         = "active"
	orgStatusDisabled       = "disabled"
	orgStatusArchived       = "archived"
	mockDeptExternalPrefix  = "mock_dept_"
)

// OrgService 超级管理员专属组织树管理、用户角色分权、启停吊销与飞书通讯录同步应用服务。
type OrgService struct {
	db                   *gorm.DB
	userRepository           *orgrepository.UserRepository
	departmentRepository     *orgrepository.DepartmentRepository
	userDepartmentRepository *orgrepository.UserDepartmentRepository
	deptAdminScopeRepository *orgrepository.DeptAdminScopeRepository
	authSessionRepository    *authrepository.AuthSessionRepository
	feishuClient         *orgclient.FeishuClient
}

func NewOrgService(
	db *gorm.DB,
	userRepository *orgrepository.UserRepository,
	departmentRepository *orgrepository.DepartmentRepository,
	userDepartmentRepository *orgrepository.UserDepartmentRepository,
	deptAdminScopeRepository *orgrepository.DeptAdminScopeRepository,
	authSessionRepository *authrepository.AuthSessionRepository,
	feishuClient *orgclient.FeishuClient,
) *OrgService {
	return &OrgService{
		db:                   db,
		userRepository:           userRepository,
		departmentRepository:     departmentRepository,
		userDepartmentRepository: userDepartmentRepository,
		deptAdminScopeRepository: deptAdminScopeRepository,
		authSessionRepository:    authSessionRepository,
		feishuClient:         feishuClient,
	}
}

func (s *OrgService) ListDepartments(actor *secmodel.AuthContext, includeArchived bool) (*orgmodel.DepartmentListResponse, error) {
	if err := s.requireActiveSuperAdmin(actor); err != nil {
		return nil, err
	}
	var rows []orgentity.DepartmentEntity
	var err error
	if includeArchived {
		rows, err = s.departmentRepository.ListAll()
	} else {
		rows, err = s.departmentRepository.ListAllActive()
	}
	if err != nil {
		return nil, err
	}
	counts, err := s.loadDepartmentActiveUserCounts()
	if err != nil {
		return nil, err
	}
	items := make([]orgmodel.DepartmentResponse, 0, len(rows))
	for _, r := range rows {
		items = append(items, orgmodel.DepartmentResponse{
			ID:         r.ID,
			ExternalID: r.ExternalID,
			ParentID:   r.ParentID,
			Name:       r.Name,
			Path:       r.Path,
			OrderIndex: r.OrderIndex,
			Status:     r.Status,
			UserCount:  counts[r.ID],
			SyncedAt:   r.SyncedAt,
			CreatedAt:  r.CreatedAt,
			UpdatedAt:  r.UpdatedAt,
		})
	}
	return &orgmodel.DepartmentListResponse{Items: items}, nil
}

func (s *OrgService) ListUsers(
	actor *secmodel.AuthContext,
	departmentID string,
	includeSubdepartments bool,
	roleFilter string,
	statusFilter string,
	query string,
	page int,
	pageSize int,
) (*orgmodel.OrgUserListResponse, error) {
	if err := s.requireActiveSuperAdmin(actor); err != nil {
		return nil, err
	}
	cleanedDept := strings.TrimSpace(departmentID)
	var filteredUserIDs []string
	hasDeptFilter := false
	if cleanedDept != "" {
		hasDeptFilter = true
		targetDept, err := s.departmentRepository.SelectByID(cleanedDept)
		if err != nil {
			return nil, err
		}
		if targetDept == nil {
			return &orgmodel.OrgUserListResponse{Items: []orgmodel.OrgUserResponse{}, Total: 0, Page: page, PageSize: pageSize}, nil
		}
		var matchedDeptIDs []string
		if includeSubdepartments {
			q := s.db.Model(&orgentity.DepartmentEntity{}).Where("path LIKE ?", targetDept.Path+"%")
			if targetDept.Status == orgStatusActive {
				q = q.Where("status = ?", orgStatusActive)
			}
			var depts []orgentity.DepartmentEntity
			if err := q.Find(&depts).Error; err != nil {
				return nil, err
			}
			for _, d := range depts {
				matchedDeptIDs = append(matchedDeptIDs, d.ID)
			}
		} else {
			matchedDeptIDs = []string{targetDept.ID}
		}
		if len(matchedDeptIDs) == 0 {
			return &orgmodel.OrgUserListResponse{Items: []orgmodel.OrgUserResponse{}, Total: 0, Page: page, PageSize: pageSize}, nil
		}
		memberships, err := s.userDepartmentRepository.ListByDepartmentIDs(matchedDeptIDs)
		if err != nil {
			return nil, err
		}
		seen := map[string]bool{}
		for _, m := range memberships {
			if !seen[m.UserID] {
				seen[m.UserID] = true
				filteredUserIDs = append(filteredUserIDs, m.UserID)
			}
		}
		if len(filteredUserIDs) == 0 {
			return &orgmodel.OrgUserListResponse{Items: []orgmodel.OrgUserResponse{}, Total: 0, Page: page, PageSize: pageSize}, nil
		}
	}

	q := s.db.Model(&orgentity.UserEntity{}).Where("deleted_time IS NULL")
	if hasDeptFilter {
		q = q.Where("id IN ?", filteredUserIDs)
	}
	if strings.TrimSpace(roleFilter) != "" {
		parsedRole, err := parseRoleOrErr(roleFilter)
		if err != nil {
			return nil, err
		}
		q = q.Where("role = ?", parsedRole.Value())
	}
	if strings.TrimSpace(statusFilter) != "" {
		st, err := parseStatusOrErr(statusFilter)
		if err != nil {
			return nil, err
		}
		q = q.Where("status = ?", st)
	}
	if trimmedQ := strings.TrimSpace(query); trimmedQ != "" {
		like := "%" + trimmedQ + "%"
		q = q.Where("display_name LIKE ? OR email LIKE ? OR employee_no LIKE ?", like, like, like)
	}

	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, err
	}
	if total == 0 {
		return &orgmodel.OrgUserListResponse{Items: []orgmodel.OrgUserResponse{}, Total: 0, Page: page, PageSize: pageSize}, nil
	}
	offset := max(0, (page-1)*pageSize)
	var pageRows []orgentity.UserEntity
	if err := q.Order("created_at ASC, id ASC").Limit(pageSize).Offset(offset).Find(&pageRows).Error; err != nil {
		return nil, err
	}
	userIDs := make([]string, 0, len(pageRows))
	for _, r := range pageRows {
		userIDs = append(userIDs, r.ID)
	}
	rels, err := s.loadOrgRelations(userIDs)
	if err != nil {
		return nil, err
	}
	items := make([]orgmodel.OrgUserResponse, 0, len(pageRows))
	for _, r := range pageRows {
		items = append(items, buildOrgUserResponse(r, rels))
	}
	return &orgmodel.OrgUserListResponse{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

func (s *OrgService) UpdateUserRole(
	actor *secmodel.AuthContext,
	userID string,
	roleValue string,
	managedDepartments []orgmodel.ManagedDepartmentInput,
) (*orgmodel.OrgUserResponse, error) {
	if err := s.requireActiveSuperAdmin(actor); err != nil {
		return nil, err
	}
	targetRole, err := parseRoleOrErr(roleValue)
	if err != nil {
		return nil, err
	}
	effectiveScopes, err := validateScopeInputs(targetRole, managedDepartments)
	if err != nil {
		return nil, err
	}
	if len(effectiveScopes) > 0 {
		reqDeptIDs := make([]string, 0, len(effectiveScopes))
		for _, sc := range effectiveScopes {
			reqDeptIDs = append(reqDeptIDs, sc.DepartmentID)
		}
		activeDepts, err := s.departmentRepository.ListActiveByIDs(reqDeptIDs)
		if err != nil {
			return nil, err
		}
		if len(activeDepts) != len(reqDeptIDs) {
			return nil, web.ErrUnprocessable("department_not_found")
		}
	}

	var updated orgentity.UserEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		sm := s.deptAdminScopeRepository.WithDB(tx)
		target, err := um.SelectByIDForUpdate(userID)
		if err != nil {
			return err
		}
		if target == nil {
			return web.ErrNotFound("user_not_found")
		}
		if target.Role == secmodel.UserRoleSuperAdmin.Value() &&
			target.Status == orgStatusActive &&
			targetRole != secmodel.UserRoleSuperAdmin {
			count, err := um.CountActiveSuperAdminsForUpdate()
			if err != nil {
				return err
			}
			if count <= 1 {
				return web.ErrConflict("last_super_admin_protected")
			}
		}
		now := config.NowUTC()
		target.Role = targetRole.Value()
		target.UpdatedAt = now
		if err := um.UpdateByID(target); err != nil {
			return err
		}
		if err := sm.DeleteByUserID(target.ID); err != nil {
			return err
		}
		grantedBy := actor.User.ID
		for _, sc := range effectiveScopes {
			if err := sm.Insert(&orgentity.DeptAdminScopeEntity{
				UserID:                target.ID,
				DepartmentID:          sc.DepartmentID,
				IncludeSubdepartments: sc.IncludeSubdepartments,
				GrantedBy:             &grantedBy,
				CreatedAt:             now,
			}); err != nil {
				return err
			}
		}
		updated = *target
		return nil
	})
	if err != nil {
		return nil, err
	}
	rels, err := s.loadOrgRelations([]string{updated.ID})
	if err != nil {
		return nil, err
	}
	resp := buildOrgUserResponse(updated, rels)
	return &resp, nil
}

func (s *OrgService) UpdateUserStatus(actor *secmodel.AuthContext, userID, statusValue string) (*orgmodel.OrgUserResponse, error) {
	if err := s.requireActiveSuperAdmin(actor); err != nil {
		return nil, err
	}
	targetStatus, err := parseStatusOrErr(statusValue)
	if err != nil {
		return nil, err
	}
	var updated orgentity.UserEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		asm := s.authSessionRepository.WithDB(tx)
		target, err := um.SelectByIDForUpdate(userID)
		if err != nil {
			return err
		}
		if target == nil {
			return web.ErrNotFound("user_not_found")
		}
		if targetStatus == orgStatusDisabled &&
			target.Role == secmodel.UserRoleSuperAdmin.Value() &&
			target.Status == orgStatusActive {
			count, err := um.CountActiveSuperAdminsForUpdate()
			if err != nil {
				return err
			}
			if count <= 1 {
				return web.ErrConflict("last_super_admin_protected")
			}
		}
		now := config.NowUTC()
		target.Status = targetStatus
		target.UpdatedAt = now
		if err := um.UpdateByID(target); err != nil {
			return err
		}
		if targetStatus == orgStatusDisabled {
			if _, err := asm.RevokeAllByUserID(target.ID, now); err != nil {
				return err
			}
		}
		updated = *target
		return nil
	})
	if err != nil {
		return nil, err
	}
	rels, err := s.loadOrgRelations([]string{updated.ID})
	if err != nil {
		return nil, err
	}
	resp := buildOrgUserResponse(updated, rels)
	return &resp, nil
}

func (s *OrgService) SyncFromFeishu(actor *secmodel.AuthContext) (*orgmodel.FeishuSyncResponse, error) {
	if err := s.requireActiveSuperAdmin(actor); err != nil {
		return nil, err
	}
	return s.doSyncFromFeishu(actor)
}

func (s *OrgService) SyncFromFeishuSystem() (*orgmodel.FeishuSyncResponse, error) {
	return s.doSyncFromFeishu(nil)
}

func (s *OrgService) doSyncFromFeishu(actor *secmodel.AuthContext) (*orgmodel.FeishuSyncResponse, error) {
	if s.feishuClient == nil || !s.feishuClient.IsEnabled() {
		return nil, web.ErrConflict("feishu_not_enabled")
	}
	rawDepts, err := s.feishuClient.ListDepartments()
	if err != nil {
		return nil, err
	}
	orderedDepts, err := ValidateAndOrderDepartments(rawDepts)
	if err != nil {
		return nil, err
	}
	deptIDs := []string{"0"}
	seenDept := map[string]bool{"0": true}
	for _, d := range orderedDepts {
		if !seenDept[d.ExternalID] {
			seenDept[d.ExternalID] = true
			deptIDs = append(deptIDs, d.ExternalID)
		}
	}
	var rawEmps []orgmodel.RemoteEmployee
	for _, did := range deptIDs {
		emps, err := s.feishuClient.ListDepartmentUsers(did)
		if err != nil {
			return nil, err
		}
		rawEmps = append(rawEmps, emps...)
	}
	activeEmps, inactiveEmps := mergeRemoteEmployees(rawEmps)

	var result *orgmodel.FeishuSyncResponse
	err = s.db.Transaction(func(tx *gorm.DB) error {
		if actor != nil {
			if err := s.requireActiveSuperAdmin(actor); err != nil {
				return err
			}
		}
		now := config.NowUTC()
		dm := s.departmentRepository.WithDB(tx)
		um := s.userRepository.WithDB(tx)
		udm := s.userDepartmentRepository.WithDB(tx)
		asm := s.authSessionRepository.WithDB(tx)

		existingDepts, err := dm.ListAll()
		if err != nil {
			return err
		}
		existingUsers, err := um.ListAllNotDeleted()
		if err != nil {
			return err
		}

		hasActiveNonMockDept := false
		for _, d := range existingDepts {
			if d.Status == orgStatusActive && !strings.HasPrefix(d.ExternalID, mockDeptExternalPrefix) {
				hasActiveNonMockDept = true
				break
			}
		}
		if len(orderedDepts) == 0 && hasActiveNonMockDept {
			return web.ErrUnprocessable("empty_remote_departments")
		}
		hasActiveFeishuUser := false
		for _, u := range existingUsers {
			if u.AuthProvider == "feishu" && u.Status == orgStatusActive {
				hasActiveFeishuUser = true
				break
			}
		}
		if len(activeEmps) == 0 && len(inactiveEmps) == 0 && hasActiveFeishuUser {
			return web.ErrUnprocessable("empty_remote_employees")
		}

		existingByExt := map[string]*orgentity.DepartmentEntity{}
		for i := range existingDepts {
			existingByExt[existingDepts[i].ExternalID] = &existingDepts[i]
		}
		synced := map[string]*orgentity.DepartmentEntity{}
		for _, remote := range orderedDepts {
			dept := existingByExt[remote.ExternalID]
			isNew := dept == nil
			if isNew {
				dept = &orgentity.DepartmentEntity{
					ID:         common.NewID("dept"),
					ExternalID: remote.ExternalID,
					CreatedAt:  now,
				}
			}
			var parent *orgentity.DepartmentEntity
			if remote.ParentExternalID != "" {
				parent = synced[remote.ParentExternalID]
			}
			pathPrefix := "/"
			var parentID *string
			if parent != nil {
				pathPrefix = parent.Path
				pid := parent.ID
				parentID = &pid
			}
			path := pathPrefix + dept.ID + "/"
			if len(path) > MaxDepartmentPathLength {
				return web.ErrUnprocessable("department_path_too_long")
			}
			dept.ParentID = parentID
			dept.Path = path
			dept.Name = remote.Name
			dept.OrderIndex = remote.OrderIndex
			dept.Status = orgStatusActive
			dept.SyncedAt = &now
			dept.UpdatedAt = now
			if isNew {
				if err := dm.Insert(dept); err != nil {
					return err
				}
			} else {
				if err := dm.UpdateByID(dept); err != nil {
					return err
				}
			}
			synced[remote.ExternalID] = dept
		}

		archived := 0
		for i := range existingDepts {
			d := &existingDepts[i]
			if _, ok := synced[d.ExternalID]; !ok &&
				!strings.HasPrefix(d.ExternalID, mockDeptExternalPrefix) &&
				d.Status != orgStatusArchived {
				d.Status = orgStatusArchived
				d.UpdatedAt = now
				if err := dm.UpdateByID(d); err != nil {
					return err
				}
				archived++
			}
		}

		byUnion := map[string]*orgentity.UserEntity{}
		byOpen := map[string]*orgentity.UserEntity{}
		emailOwners := map[string]string{}
		departed := map[string]*orgentity.UserEntity{}
		for i := range existingUsers {
			u := &existingUsers[i]
			if u.ExternalUnionID != nil && *u.ExternalUnionID != "" {
				byUnion[*u.ExternalUnionID] = u
			}
			if u.ExternalOpenID != nil && *u.ExternalOpenID != "" {
				byOpen[*u.ExternalOpenID] = u
			}
			if u.Email != nil && *u.Email != "" {
				emailOwners[*u.Email] = u.ID
			}
			if u.AuthProvider == "feishu" && u.Status == orgStatusActive {
				departed[u.ID] = u
			}
		}

		activeIDs := map[string]bool{}
		upserted := 0
		for _, emp := range activeEmps {
			matched := matchEmployee(emp, byUnion, byOpen)
			if matched != nil && matched.AuthProvider != "feishu" {
				continue
			}
			u := matched
			if u == nil {
				u = &orgentity.UserEntity{
					ID:           common.NewID("usr"),
					Role:         secmodel.UserRoleMember.Value(),
					AuthProvider: "feishu",
					CreatedAt:    now,
				}
			}
			if emp.UnionID != "" {
				v := emp.UnionID
				u.ExternalUnionID = &v
			}
			if emp.OpenID != "" {
				v := emp.OpenID
				u.ExternalOpenID = &v
			}
			if emp.Name != "" {
				v := emp.Name
				u.DisplayName = &v
			}
			if email := normalizeOptionalEmail(emp.Email); email != "" {
				owner, exists := emailOwners[email]
				if !exists || owner == u.ID {
					if u.Email != nil {
						delete(emailOwners, *u.Email)
					}
					v := email
					u.Email = &v
					emailOwners[email] = u.ID
				}
			}
			u.EmployeeNo = strPtrOrNil(emp.EmployeeNo)
			u.AvatarURL = strPtrOrNil(emp.AvatarURL)
			u.JobTitle = strPtrOrNil(emp.JobTitle)
			u.Status = orgStatusActive
			u.LastSyncedAt = &now
			u.UpdatedAt = now
			if matched == nil {
				if err := um.Insert(u); err != nil {
					return err
				}
			} else {
				if err := um.UpdateByID(u); err != nil {
					return err
				}
			}
			if u.ExternalUnionID != nil {
				byUnion[*u.ExternalUnionID] = u
			}
			if u.ExternalOpenID != nil {
				byOpen[*u.ExternalOpenID] = u
			}
			if err := udm.DeleteByUserID(u.ID); err != nil {
				return err
			}
			assigned := map[string]bool{}
			first := true
			for _, extDeptID := range emp.DepartmentExternalIDs {
				if dept, ok := synced[extDeptID]; ok && !assigned[dept.ID] {
					assigned[dept.ID] = true
					if err := udm.Insert(&orgentity.UserDepartmentEntity{
						UserID:       u.ID,
						DepartmentID: dept.ID,
						IsPrimary:    first,
					}); err != nil {
						return err
					}
					first = false
				}
			}
			activeIDs[u.ID] = true
			delete(departed, u.ID)
			upserted++
		}

		for _, emp := range inactiveEmps {
			u := matchEmployee(emp, byUnion, byOpen)
			if u != nil && u.AuthProvider == "feishu" && !activeIDs[u.ID] {
				departed[u.ID] = u
			}
		}

		disabled := 0
		var sessionsRevoked int64
		for _, u := range departed {
			if u.Status != orgStatusDisabled {
				u.Status = orgStatusDisabled
				u.LastSyncedAt = &now
				u.UpdatedAt = now
				if err := um.UpdateByID(u); err != nil {
					return err
				}
				disabled++
			}
			rev, err := asm.RevokeAllByUserID(u.ID, now)
			if err != nil {
				return err
			}
			sessionsRevoked += rev
		}

		result = &orgmodel.FeishuSyncResponse{
			DepartmentsUpserted: len(synced),
			DepartmentsArchived: archived,
			UsersUpserted:       upserted,
			UsersDisabled:       disabled,
			SessionsRevoked:     int(sessionsRevoked),
			SyncedAt:            now,
		}
		return nil
	})
	return result, err
}

func (s *OrgService) GetUserOrgMembership(userID string) (*authmodel.UserOrgMembership, error) {
	rels, err := s.loadOrgRelations([]string{userID})
	if err != nil {
		return nil, err
	}
	depts := rels.departments[userID]
	if depts == nil {
		depts = []authmodel.UserDepartmentItem{}
	}
	scopes := rels.scopes[userID]
	managedIDs := make([]string, 0, len(scopes))
	for _, sc := range scopes {
		managedIDs = append(managedIDs, sc.DepartmentID)
	}
	return &authmodel.UserOrgMembership{
		Departments:          depts,
		ManagedDepartmentIDs: managedIDs,
	}, nil
}

func (s *OrgService) ListActiveMockUsers() ([]orgmodel.OrgUserResponse, error) {
	rows, err := s.userRepository.ListActiveMockUsers()
	if err != nil {
		return nil, err
	}
	ids := make([]string, 0, len(rows))
	for _, r := range rows {
		ids = append(ids, r.ID)
	}
	rels, err := s.loadOrgRelations(ids)
	if err != nil {
		return nil, err
	}
	out := make([]orgmodel.OrgUserResponse, 0, len(rows))
	for _, r := range rows {
		out = append(out, buildOrgUserResponse(r, rels))
	}
	return out, nil
}

// ValidateAndOrderDepartments 在内存中执行部门树去重、环路检测与深度校验，并按父先于子拓扑排序。
func ValidateAndOrderDepartments(departments []orgmodel.RemoteDepartment) ([]orgmodel.RemoteDepartment, error) {
	activeByExt := map[string]orgmodel.RemoteDepartment{}
	var extOrder []string
	for _, d := range departments {
		if d.IsDeleted {
			continue
		}
		extID := strings.TrimSpace(d.ExternalID)
		if extID == "" {
			return nil, web.ErrUnprocessable("department_external_id_empty")
		}
		if _, exists := activeByExt[extID]; exists {
			return nil, web.ErrUnprocessable("duplicate_department_external_id")
		}
		parentExt := strings.TrimSpace(d.ParentExternalID)
		if parentExt == "0" {
			parentExt = ""
		}
		name := strings.TrimSpace(d.Name)
		if name == "" {
			name = extID
		}
		if runes := []rune(name); len(runes) > 120 {
			name = string(runes[:120])
		}
		activeByExt[extID] = orgmodel.RemoteDepartment{
			ExternalID:       extID,
			ParentExternalID: parentExt,
			Name:             name,
			OrderIndex:       d.OrderIndex,
			IsDeleted:        false,
		}
		extOrder = append(extOrder, extID)
	}

	depths := map[string]int{}
	for _, extID := range extOrder {
		if _, ok := depths[extID]; ok {
			continue
		}
		var chain []string
		visiting := map[string]bool{}
		cur := extID
		for cur != "" {
			if _, ok := activeByExt[cur]; !ok {
				break
			}
			if _, ok := depths[cur]; ok {
				break
			}
			if visiting[cur] {
				return nil, web.ErrUnprocessable("department_cycle_detected")
			}
			visiting[cur] = true
			chain = append(chain, cur)
			parent := activeByExt[cur].ParentExternalID
			if parent != "" {
				if _, exists := activeByExt[parent]; exists {
					cur = parent
					continue
				}
			}
			cur = ""
		}
		baseDepth := 0
		if cur != "" {
			baseDepth = depths[cur]
		}
		for i, offset := len(chain)-1, 1; i >= 0; i, offset = i-1, offset+1 {
			nodeDepth := baseDepth + offset
			if nodeDepth > MaxDepartmentDepth {
				return nil, web.ErrUnprocessable("department_depth_exceeded")
			}
			depths[chain[i]] = nodeDepth
		}
	}

	sort.Slice(extOrder, func(i, j int) bool {
		a, b := extOrder[i], extOrder[j]
		if depths[a] != depths[b] {
			return depths[a] < depths[b]
		}
		if activeByExt[a].OrderIndex != activeByExt[b].OrderIndex {
			return activeByExt[a].OrderIndex < activeByExt[b].OrderIndex
		}
		return a < b
	})
	ordered := make([]orgmodel.RemoteDepartment, 0, len(extOrder))
	for _, id := range extOrder {
		ordered = append(ordered, activeByExt[id])
	}
	return ordered, nil
}

func (s *OrgService) requireActiveSuperAdmin(actor *secmodel.AuthContext) error {
	if actor == nil || actor.SessionID == "" {
		return web.ErrForbidden("admin_required")
	}
	now := config.NowUTC()
	sess, err := s.authSessionRepository.SelectActiveByIDAndUser(actor.SessionID, actor.User.ID, now)
	if err != nil {
		return err
	}
	if sess == nil {
		return web.ErrForbidden("admin_required")
	}
	user, err := s.userRepository.SelectActiveByID(actor.User.ID)
	if err != nil {
		return err
	}
	if user == nil || user.Role != secmodel.UserRoleSuperAdmin.Value() {
		return web.ErrForbidden("admin_required")
	}
	return nil
}

func (s *OrgService) loadDepartmentActiveUserCounts() (map[string]int64, error) {
	activeUsers, err := s.userRepository.ListActiveNotDeleted()
	if err != nil {
		return nil, err
	}
	activeSet := make(map[string]bool, len(activeUsers))
	for _, u := range activeUsers {
		activeSet[u.ID] = true
	}
	memberships, err := s.userDepartmentRepository.ListAll()
	if err != nil {
		return nil, err
	}
	counts := map[string]int64{}
	for _, m := range memberships {
		if activeSet[m.UserID] {
			counts[m.DepartmentID]++
		}
	}
	return counts, nil
}

type orgRelations struct {
	departments map[string][]authmodel.UserDepartmentItem
	scopes      map[string][]orgmodel.DeptAdminScopeResponse
}

func (s *OrgService) loadOrgRelations(userIDs []string) (*orgRelations, error) {
	rels := &orgRelations{
		departments: map[string][]authmodel.UserDepartmentItem{},
		scopes:      map[string][]orgmodel.DeptAdminScopeResponse{},
	}
	if len(userIDs) == 0 {
		return rels, nil
	}
	activeDepts, err := s.departmentRepository.ListAllActive()
	if err != nil {
		return nil, err
	}
	deptMap := make(map[string]orgentity.DepartmentEntity, len(activeDepts))
	for _, d := range activeDepts {
		deptMap[d.ID] = d
	}
	memberships, err := s.userDepartmentRepository.ListByUserIDs(userIDs)
	if err != nil {
		return nil, err
	}
	for _, m := range memberships {
		if dept, ok := deptMap[m.DepartmentID]; ok {
			rels.departments[m.UserID] = append(rels.departments[m.UserID], authmodel.UserDepartmentItem{
				ID:        dept.ID,
				Name:      dept.Name,
				Path:      dept.Path,
				IsPrimary: m.IsPrimary,
			})
		}
	}
	scopes, err := s.deptAdminScopeRepository.ListByUserIDs(userIDs)
	if err != nil {
		return nil, err
	}
	for _, sc := range scopes {
		if dept, ok := deptMap[sc.DepartmentID]; ok {
			rels.scopes[sc.UserID] = append(rels.scopes[sc.UserID], orgmodel.DeptAdminScopeResponse{
				DepartmentID:          dept.ID,
				DepartmentName:        dept.Name,
				DepartmentPath:        dept.Path,
				IncludeSubdepartments: sc.IncludeSubdepartments,
			})
		}
	}
	return rels, nil
}

func buildOrgUserResponse(row orgentity.UserEntity, rels *orgRelations) orgmodel.OrgUserResponse {
	depts := rels.departments[row.ID]
	if depts == nil {
		depts = []authmodel.UserDepartmentItem{}
	}
	scopes := rels.scopes[row.ID]
	if scopes == nil {
		scopes = []orgmodel.DeptAdminScopeResponse{}
	}
	managedIDs := make([]string, 0, len(scopes))
	for _, sc := range scopes {
		managedIDs = append(managedIDs, sc.DepartmentID)
	}
	return orgmodel.OrgUserResponse{
		ID:                   row.ID,
		Email:                row.Email,
		DisplayName:          row.DisplayName,
		Role:                 secmodel.UserRole(row.Role),
		Status:               row.Status,
		AuthProvider:         row.AuthProvider,
		EmployeeNo:           row.EmployeeNo,
		JobTitle:             row.JobTitle,
		AvatarURL:            row.AvatarURL,
		LastSyncedAt:         row.LastSyncedAt,
		CreatedAt:            row.CreatedAt,
		UpdatedAt:            row.UpdatedAt,
		Departments:          depts,
		ManagedDepartments:   scopes,
		ManagedDepartmentIDs: managedIDs,
	}
}

func parseRoleOrErr(raw string) (secmodel.UserRole, error) {
	role, err := secmodel.ParseUserRole(strings.TrimSpace(raw))
	if err != nil {
		return "", web.ErrUnprocessable("user_role_invalid")
	}
	return role, nil
}

func parseStatusOrErr(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s != orgStatusActive && s != orgStatusDisabled {
		return "", web.ErrUnprocessable("user_status_invalid")
	}
	return s, nil
}

func validateScopeInputs(role secmodel.UserRole, inputs []orgmodel.ManagedDepartmentInput) ([]orgmodel.ManagedDepartmentInput, error) {
	if role != secmodel.UserRoleDeptAdmin {
		return nil, nil
	}
	if len(inputs) == 0 {
		return nil, web.ErrUnprocessable("dept_admin_departments_required")
	}
	seen := map[string]bool{}
	cleaned := make([]orgmodel.ManagedDepartmentInput, 0, len(inputs))
	for _, item := range inputs {
		did := strings.TrimSpace(item.DepartmentID)
		if did == "" {
			return nil, web.ErrUnprocessable("dept_admin_departments_required")
		}
		if seen[did] {
			return nil, web.ErrUnprocessable("duplicate_department_scope")
		}
		seen[did] = true
		cleaned = append(cleaned, orgmodel.ManagedDepartmentInput{
			DepartmentID:          did,
			IncludeSubdepartments: item.IncludeSubdepartments,
		})
	}
	return cleaned, nil
}

func mergeRemoteEmployees(emps []orgmodel.RemoteEmployee) (active []orgmodel.RemoteEmployee, inactive []orgmodel.RemoteEmployee) {
	merged := map[string]orgmodel.RemoteEmployee{}
	var keys []string
	openToKey := map[string]string{}
	for _, emp := range emps {
		if emp.UnionID == "" && emp.OpenID == "" {
			continue
		}
		key := "o:" + emp.OpenID
		if emp.UnionID != "" {
			key = "u:" + emp.UnionID
		} else if existingKey, ok := openToKey[emp.OpenID]; ok {
			key = existingKey
		}
		if emp.UnionID != "" && emp.OpenID != "" {
			priorOpen := "o:" + emp.OpenID
			if prior, ok := merged[priorOpen]; ok && key != priorOpen {
				delete(merged, priorOpen)
				if existing, ok2 := merged[key]; ok2 {
					merged[key] = combineEmployees(existing, prior)
				} else {
					merged[key] = prior
					keys = append(keys, key)
				}
			}
			openToKey[emp.OpenID] = key
		}
		if existing, ok := merged[key]; ok {
			merged[key] = combineEmployees(existing, emp)
		} else {
			merged[key] = emp
			keys = append(keys, key)
		}
	}
	for _, k := range keys {
		emp, ok := merged[k]
		if !ok {
			continue
		}
		if emp.IsActive {
			active = append(active, emp)
		} else {
			inactive = append(inactive, emp)
		}
	}
	return active, inactive
}

func combineEmployees(a, b orgmodel.RemoteEmployee) orgmodel.RemoteEmployee {
	seen := map[string]bool{}
	var depts []string
	for _, d := range append(append([]string{}, a.DepartmentExternalIDs...), b.DepartmentExternalIDs...) {
		if !seen[d] {
			seen[d] = true
			depts = append(depts, d)
		}
	}
	pick := func(x, y string) string {
		if x != "" {
			return x
		}
		return y
	}
	return orgmodel.RemoteEmployee{
		UnionID:               pick(a.UnionID, b.UnionID),
		OpenID:                pick(a.OpenID, b.OpenID),
		Name:                  pick(a.Name, b.Name),
		Email:                 pick(a.Email, b.Email),
		EmployeeNo:            pick(a.EmployeeNo, b.EmployeeNo),
		AvatarURL:             pick(a.AvatarURL, b.AvatarURL),
		JobTitle:              pick(a.JobTitle, b.JobTitle),
		DepartmentExternalIDs: depts,
		IsActive:              a.IsActive && b.IsActive,
	}
}

func matchEmployee(emp orgmodel.RemoteEmployee, byUnion, byOpen map[string]*orgentity.UserEntity) *orgentity.UserEntity {
	if emp.UnionID != "" {
		if u, ok := byUnion[emp.UnionID]; ok {
			return u
		}
	}
	if emp.OpenID != "" {
		if u, ok := byOpen[emp.OpenID]; ok {
			return u
		}
	}
	return nil
}

func normalizeOptionalEmail(email string) string {
	s := strings.ToLower(strings.TrimSpace(email))
	if s == "" || len(s) > 320 || !strings.Contains(s, "@") {
		return ""
	}
	return s
}

func strPtrOrNil(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

// SeedMockOrganization 非生产 Mock 模式启动期幂等植入模拟组织架构与测试账号，对应 MockOrgSeeder.java。
func SeedMockOrganization(db *gorm.DB) error {
	now := config.NowUTC()
	type mockDept struct {
		id         string
		externalID string
		parentID   *string
		name       string
		path       string
		orderIndex int
	}
	rootID := "dept_mock_hq"
	rndID := "dept_mock_rnd"
	bizID := "dept_mock_biz"
	depts := []mockDept{
		{id: rootID, externalID: "mock_dept_hq", parentID: nil, name: "Athena 总部", path: "/" + rootID + "/", orderIndex: 0},
		{id: rndID, externalID: "mock_dept_rnd", parentID: &rootID, name: "研发中心", path: "/" + rootID + "/" + rndID + "/", orderIndex: 1},
		{id: "dept_mock_ai", externalID: "mock_dept_ai", parentID: &rndID, name: "AI 平台部", path: "/" + rootID + "/" + rndID + "/dept_mock_ai/", orderIndex: 1},
		{id: bizID, externalID: "mock_dept_biz", parentID: &rootID, name: "业务运营部", path: "/" + rootID + "/" + bizID + "/", orderIndex: 2},
	}
	return db.Transaction(func(tx *gorm.DB) error {
		for _, d := range depts {
			var existing orgentity.DepartmentEntity
			err := tx.Where("id = ?", d.id).First(&existing).Error
			if err == gorm.ErrRecordNotFound {
				if err := tx.Create(&orgentity.DepartmentEntity{
					ID:         d.id,
					ExternalID: d.externalID,
					ParentID:   d.parentID,
					Name:       d.name,
					Path:       d.path,
					OrderIndex: d.orderIndex,
					Status:     orgStatusActive,
					SyncedAt:   &now,
					CreatedAt:  now,
					UpdatedAt:  now,
				}).Error; err != nil {
					return err
				}
			} else if err != nil {
				return err
			}
		}

		type mockUser struct {
			id          string
			email       string
			displayName string
			role        secmodel.UserRole
			empNo       string
			jobTitle    string
			deptID      string
			manageDept  string
			manageSub   bool
		}
		users := []mockUser{
			{id: "usr_mock_super_admin", email: "admin.mock@athena.local", displayName: "林致远（超管）", role: secmodel.UserRoleSuperAdmin, empNo: "E0001", jobTitle: "平台超级管理员", deptID: rootID},
			{id: "usr_mock_rnd_admin", email: "rnd.admin@athena.local", displayName: "陈明（研发主管）", role: secmodel.UserRoleDeptAdmin, empNo: "E0002", jobTitle: "研发中心负责人", deptID: rndID, manageDept: rndID, manageSub: true},
			{id: "usr_mock_ai_member", email: "ai.member@athena.local", displayName: "周晴（AI工程师）", role: secmodel.UserRoleMember, empNo: "E0003", jobTitle: "高级算法工程师", deptID: "dept_mock_ai"},
			{id: "usr_mock_biz_member", email: "biz.member@athena.local", displayName: "赵峰（运营专员）", role: secmodel.UserRoleMember, empNo: "E0004", jobTitle: "业务运营专员", deptID: bizID},
		}
		for _, u := range users {
			var existing orgentity.UserEntity
			err := tx.Where("id = ?", u.id).First(&existing).Error
			if err == gorm.ErrRecordNotFound {
				email, name, empNo, title := u.email, u.displayName, u.empNo, u.jobTitle
				if err := tx.Create(&orgentity.UserEntity{
					ID:           u.id,
					Email:        &email,
					DisplayName:  &name,
					Status:       orgStatusActive,
					Role:         u.role.Value(),
					AuthProvider: "mock",
					EmployeeNo:   &empNo,
					JobTitle:     &title,
					LastSyncedAt: &now,
					CreatedAt:    now,
					UpdatedAt:    now,
				}).Error; err != nil {
					return err
				}
				_ = tx.Create(&orgentity.UserDepartmentEntity{
					UserID:       u.id,
					DepartmentID: u.deptID,
					IsPrimary:    true,
				}).Error
				if u.manageDept != "" {
					grantedBy := "usr_mock_super_admin"
					_ = tx.Create(&orgentity.DeptAdminScopeEntity{
						UserID:                u.id,
						DepartmentID:          u.manageDept,
						IncludeSubdepartments: u.manageSub,
						GrantedBy:             &grantedBy,
						CreatedAt:             now,
					}).Error
				}
			} else if err != nil {
				return err
			}
		}
		return nil
	})
}

// Keep time import used cleanly.
var _ = time.UTC
