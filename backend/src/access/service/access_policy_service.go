package service

import (
	"strings"

	accentity "athena-golang/src/access/entity"
	accrepository "athena-golang/src/access/repository"
	accmodel "athena-golang/src/access/model"
	"athena-golang/src/common"
	"athena-golang/src/config"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const statusActive = "active"

// AccessPolicyService 统一三层权限引擎应用服务：实时鉴权、可读资源过滤与可见性配置校验。
type AccessPolicyService struct {
	db                   *gorm.DB
	userRepository           *orgrepository.UserRepository
	departmentRepository     *orgrepository.DepartmentRepository
	userDepartmentRepository *orgrepository.UserDepartmentRepository
	deptAdminScopeRepository *orgrepository.DeptAdminScopeRepository
	grantRepository          *accrepository.ResourceVisibilityGrantRepository
}

func NewAccessPolicyService(
	db *gorm.DB,
	userRepository *orgrepository.UserRepository,
	departmentRepository *orgrepository.DepartmentRepository,
	userDepartmentRepository *orgrepository.UserDepartmentRepository,
	deptAdminScopeRepository *orgrepository.DeptAdminScopeRepository,
	grantRepository *accrepository.ResourceVisibilityGrantRepository,
) *AccessPolicyService {
	return &AccessPolicyService{
		db:                   db,
		userRepository:           userRepository,
		departmentRepository:     departmentRepository,
		userDepartmentRepository: userDepartmentRepository,
		deptAdminScopeRepository: deptAdminScopeRepository,
		grantRepository:          grantRepository,
	}
}

func (s *AccessPolicyService) GetUserSnapshot(userID string) (*accmodel.UserAccessSnapshot, error) {
	trimmed := strings.TrimSpace(userID)
	if trimmed == "" {
		return nil, nil
	}
	user, err := s.userRepository.SelectActiveOrNotDeletedByID(trimmed)
	if err != nil {
		return nil, err
	}
	if user == nil {
		return nil, nil
	}
	role, err := secmodel.ParseUserRole(user.Role)
	if err != nil {
		return nil, err
	}
	isActive := user.Status == statusActive
	if !isActive {
		return &accmodel.UserAccessSnapshot{
			UserID:                      user.ID,
			Role:                        role,
			IsActive:                    false,
			DirectDepartmentIDs:         map[string]bool{},
			AncestorDepartmentIDs:       map[string]bool{},
			ManagedDepartmentIDs:        map[string]bool{},
			SubtreeManagedDepartmentIDs: map[string]bool{},
		}, nil
	}

	memberships, err := s.userDepartmentRepository.ListByUserID(user.ID)
	if err != nil {
		return nil, err
	}
	memberDeptIDs := make([]string, 0, len(memberships))
	for _, m := range memberships {
		memberDeptIDs = append(memberDeptIDs, m.DepartmentID)
	}

	directIDs := map[string]bool{}
	candidateAncestors := map[string]bool{}
	if len(memberDeptIDs) > 0 {
		activeMemberDepts, err := s.departmentRepository.ListActiveByIDs(memberDeptIDs)
		if err != nil {
			return nil, err
		}
		for _, dept := range activeMemberDepts {
			directIDs[dept.ID] = true
			candidateAncestors[dept.ID] = true
			for _, id := range ParseDepartmentPathIDs(dept.Path) {
				candidateAncestors[id] = true
			}
		}
	}

	ancestorIDs := make(map[string]bool, len(directIDs))
	for id := range directIDs {
		ancestorIDs[id] = true
	}
	var extraAncestors []string
	for id := range candidateAncestors {
		if !directIDs[id] {
			extraAncestors = append(extraAncestors, id)
		}
	}
	if len(extraAncestors) > 0 {
		activeExtra, err := s.departmentRepository.ListActiveByIDs(extraAncestors)
		if err != nil {
			return nil, err
		}
		for _, dept := range activeExtra {
			ancestorIDs[dept.ID] = true
		}
	}

	managedIDs := map[string]bool{}
	subtreeManagedIDs := map[string]bool{}
	if role == secmodel.UserRoleDeptAdmin {
		scopes, err := s.deptAdminScopeRepository.ListByUserID(user.ID)
		if err != nil {
			return nil, err
		}
		if len(scopes) > 0 {
			scopeFlags := make(map[string]bool, len(scopes))
			scopeDeptIDs := make([]string, 0, len(scopes))
			for _, sc := range scopes {
				scopeFlags[sc.DepartmentID] = sc.IncludeSubdepartments
				scopeDeptIDs = append(scopeDeptIDs, sc.DepartmentID)
			}
			activeScopedDepts, err := s.departmentRepository.ListActiveByIDs(scopeDeptIDs)
			if err != nil {
				return nil, err
			}
			var subtreePaths []string
			for _, dept := range activeScopedDepts {
				managedIDs[dept.ID] = true
				if scopeFlags[dept.ID] {
					subtreeManagedIDs[dept.ID] = true
					if dept.Path != "" {
						subtreePaths = append(subtreePaths, dept.Path)
					}
				}
			}
			if len(subtreePaths) > 0 {
				allActive, err := s.departmentRepository.ListAllActive()
				if err != nil {
					return nil, err
				}
				for _, dept := range allActive {
					for _, prefix := range subtreePaths {
						if strings.HasPrefix(dept.Path, prefix) {
							managedIDs[dept.ID] = true
							subtreeManagedIDs[dept.ID] = true
							break
						}
					}
				}
			}
		}
	}

	return &accmodel.UserAccessSnapshot{
		UserID:                      user.ID,
		Role:                        role,
		IsActive:                    true,
		DirectDepartmentIDs:         directIDs,
		AncestorDepartmentIDs:       ancestorIDs,
		ManagedDepartmentIDs:        managedIDs,
		SubtreeManagedDepartmentIDs: subtreeManagedIDs,
	}, nil
}

func (s *AccessPolicyService) CanReadTarget(userID string, target *accmodel.ResourceAccessTarget) (bool, error) {
	snapshot, err := s.GetUserSnapshot(userID)
	if err != nil {
		return false, err
	}
	return s.CanReadTargetWithSnapshot(snapshot, target)
}

func (s *AccessPolicyService) CanReadTargetWithSnapshot(snapshot *accmodel.UserAccessSnapshot, target *accmodel.ResourceAccessTarget) (bool, error) {
	if snapshot == nil || !snapshot.IsActive || target == nil {
		return false, nil
	}
	if target.VisibilityScope != accmodel.VisibilityScopeDepartment || snapshot.Role == secmodel.UserRoleSuperAdmin {
		return EvaluateCanRead(snapshot, target, nil, nil), nil
	}
	grants, err := s.ListGrants(target.ResourceType, target.ResourceID)
	if err != nil {
		return false, err
	}
	activeDeptIDs, err := s.loadActiveGrantDepartmentIDs(grants)
	if err != nil {
		return false, err
	}
	return EvaluateCanRead(snapshot, target, grants, activeDeptIDs), nil
}

func (s *AccessPolicyService) FilterReadableTargets(
	userID string,
	resourceType accmodel.ResourceType,
	candidates []accmodel.ResourceAccessTarget,
) ([]accmodel.ResourceAccessTarget, error) {
	if len(candidates) == 0 {
		return nil, nil
	}
	snapshot, err := s.GetUserSnapshot(userID)
	if err != nil || snapshot == nil || !snapshot.IsActive {
		return nil, err
	}
	var deptResourceIDs []string
	for _, t := range candidates {
		if t.VisibilityScope == accmodel.VisibilityScopeDepartment {
			deptResourceIDs = append(deptResourceIDs, t.ResourceID)
		}
	}
	grantsMap, err := s.ListGrantsForResources(resourceType, deptResourceIDs)
	if err != nil {
		return nil, err
	}
	var allGrants []accmodel.VisibilityGrant
	for _, list := range grantsMap {
		allGrants = append(allGrants, list...)
	}
	activeDeptIDs, err := s.loadActiveGrantDepartmentIDs(allGrants)
	if err != nil {
		return nil, err
	}
	var readable []accmodel.ResourceAccessTarget
	for i := range candidates {
		t := candidates[i]
		if EvaluateCanRead(snapshot, &t, grantsMap[t.ResourceID], activeDeptIDs) {
			readable = append(readable, t)
		}
	}
	return readable, nil
}

func (s *AccessPolicyService) CanCreateResource(
	userID string,
	resourceType accmodel.ResourceType,
	visibilityScope accmodel.VisibilityScope,
	ownerDepartmentID string,
) (bool, error) {
	snapshot, err := s.GetUserSnapshot(userID)
	if err != nil {
		return false, err
	}
	return EvaluateCanManage(snapshot, resourceType, visibilityScope, userID, ownerDepartmentID), nil
}

func (s *AccessPolicyService) CanManageResource(userID string, target *accmodel.ResourceAccessTarget) (bool, error) {
	if target == nil {
		return false, nil
	}
	snapshot, err := s.GetUserSnapshot(userID)
	if err != nil {
		return false, err
	}
	return EvaluateCanManage(snapshot, target.ResourceType, target.VisibilityScope, target.OwnerID, target.OwnerDepartmentID), nil
}

func (s *AccessPolicyService) RequireReadableOrNotFound(userID string, target *accmodel.ResourceAccessTarget, notFoundCode string) error {
	if target == nil {
		return web.ErrNotFound(notFoundCode)
	}
	ok, err := s.CanReadTarget(userID, target)
	if err != nil {
		return err
	}
	if !ok {
		return web.ErrNotFound(notFoundCode)
	}
	return nil
}

func (s *AccessPolicyService) RequireManageable(userID string, target *accmodel.ResourceAccessTarget, notFoundCode string) error {
	snapshot, err := s.GetUserSnapshot(userID)
	if err != nil {
		return err
	}
	ok, err := s.CanReadTargetWithSnapshot(snapshot, target)
	if err != nil {
		return err
	}
	if target == nil || !ok {
		return web.ErrNotFound(notFoundCode)
	}
	if !EvaluateCanManage(snapshot, target.ResourceType, target.VisibilityScope, target.OwnerID, target.OwnerDepartmentID) {
		return web.ErrForbidden("permission_denied")
	}
	return nil
}

func (s *AccessPolicyService) ResolveAndValidateVisibility(
	userID string,
	resourceType accmodel.ResourceType,
	visibilityScope accmodel.VisibilityScope,
	ownerDepartmentID string,
	visibilityGrants []accmodel.VisibilityGrantInput,
	hasVisibilityGrants bool,
	forCreate bool,
	existingTarget *accmodel.ResourceAccessTarget,
	preserveExistingGrantsWhenNone bool,
) (*accmodel.ResolvedVisibilityConfig, error) {
	if visibilityScope == accmodel.VisibilityScopePersonal && !resourceType.SupportsPersonalScope() {
		return nil, web.ErrUnprocessable("visibility_scope_unsupported")
	}
	normalizedDept := strings.TrimSpace(ownerDepartmentID)
	if visibilityScope == accmodel.VisibilityScopeDepartment {
		if normalizedDept == "" {
			return nil, web.ErrUnprocessable("owner_department_required")
		}
	} else {
		if normalizedDept != "" {
			return nil, web.ErrUnprocessable("owner_department_not_allowed")
		}
		if hasVisibilityGrants && len(visibilityGrants) > 0 {
			return nil, web.ErrUnprocessable("visibility_grants_not_allowed")
		}
	}

	snapshot, err := s.GetUserSnapshot(userID)
	if err != nil {
		return nil, err
	}
	if snapshot == nil || !snapshot.IsActive {
		return nil, web.ErrForbidden("permission_denied")
	}
	if existingTarget != nil &&
		!EvaluateCanManage(snapshot, existingTarget.ResourceType, existingTarget.VisibilityScope, existingTarget.OwnerID, existingTarget.OwnerDepartmentID) {
		return nil, web.ErrForbidden("permission_denied")
	}
	targetOwnerID := userID
	if !forCreate && existingTarget != nil {
		targetOwnerID = existingTarget.OwnerID
	}
	if !EvaluateCanManage(snapshot, resourceType, visibilityScope, targetOwnerID, normalizedDept) {
		return nil, web.ErrForbidden("permission_denied")
	}
	if visibilityScope != accmodel.VisibilityScopeDepartment {
		return &accmodel.ResolvedVisibilityConfig{
			VisibilityScope: visibilityScope,
			Grants:          []accmodel.VisibilityGrantInput{},
		}, nil
	}

	activeDepts, err := s.listActiveDepartmentIDs([]string{normalizedDept})
	if err != nil {
		return nil, err
	}
	if !activeDepts[normalizedDept] {
		return nil, web.ErrUnprocessable("owner_department_not_found")
	}

	if !hasVisibilityGrants {
		if !forCreate &&
			preserveExistingGrantsWhenNone &&
			existingTarget != nil &&
			existingTarget.VisibilityScope == accmodel.VisibilityScopeDepartment &&
			normalizedDept == existingTarget.OwnerDepartmentID {
			return &accmodel.ResolvedVisibilityConfig{
				VisibilityScope:   visibilityScope,
				OwnerDepartmentID: normalizedDept,
				Grants:            nil,
			}, nil
		}
		defaultIncludeSub := snapshot.Role == secmodel.UserRoleSuperAdmin || snapshot.SubtreeManagedDepartmentIDs[normalizedDept]
		return &accmodel.ResolvedVisibilityConfig{
			VisibilityScope:   visibilityScope,
			OwnerDepartmentID: normalizedDept,
			Grants: []accmodel.VisibilityGrantInput{
				{
					TargetType:            accmodel.GrantTargetTypeDepartment,
					TargetID:              normalizedDept,
					IncludeSubdepartments: defaultIncludeSub,
				},
			},
		}, nil
	}

	validated, err := s.validateExplicitGrants(snapshot, visibilityGrants)
	if err != nil {
		return nil, err
	}
	return &accmodel.ResolvedVisibilityConfig{
		VisibilityScope:   visibilityScope,
		OwnerDepartmentID: normalizedDept,
		Grants:            validated,
	}, nil
}

// WithDB binds grant writes to the transaction that publishes the resource.
func (s *AccessPolicyService) WithDB(tx *gorm.DB) *AccessPolicyService {
	bound := *s
	bound.db = tx
	bound.grantRepository = s.grantRepository.WithDB(tx)
	return &bound
}

func (s *AccessPolicyService) ReplaceResourceGrants(
	resourceType accmodel.ResourceType,
	resourceID string,
	grants []accmodel.VisibilityGrantInput,
) ([]accmodel.VisibilityGrant, error) {
	var saved []accmodel.VisibilityGrant
	err := s.db.Transaction(func(tx *gorm.DB) error {
		gm := s.grantRepository.WithDB(tx)
		if err := gm.DeleteByResource(resourceType.Value(), resourceID); err != nil {
			return err
		}
		if len(grants) == 0 {
			return nil
		}
		now := config.NowUTC()
		saved = make([]accmodel.VisibilityGrant, 0, len(grants))
		for _, in := range grants {
			e := &accentity.ResourceVisibilityGrantEntity{
				ID:                    common.NewID("rvg"),
				ResourceType:          resourceType.Value(),
				ResourceID:            resourceID,
				TargetType:            in.TargetType.Value(),
				TargetID:              in.TargetID,
				IncludeSubdepartments: in.IncludeSubdepartments,
				CreatedAt:             now,
			}
			if err := gm.Insert(e); err != nil {
				return err
			}
			saved = append(saved, toGrantModel(*e))
		}
		return nil
	})
	return saved, err
}

func (s *AccessPolicyService) DeleteResourceGrants(resourceType accmodel.ResourceType, resourceID string) error {
	return s.grantRepository.DeleteByResource(resourceType.Value(), resourceID)
}

func (s *AccessPolicyService) ListGrants(resourceType accmodel.ResourceType, resourceID string) ([]accmodel.VisibilityGrant, error) {
	rows, err := s.grantRepository.ListByResource(resourceType.Value(), resourceID)
	if err != nil {
		return nil, err
	}
	out := make([]accmodel.VisibilityGrant, 0, len(rows))
	for _, r := range rows {
		out = append(out, toGrantModel(r))
	}
	return out, nil
}

func (s *AccessPolicyService) ListGrantsForResources(resourceType accmodel.ResourceType, resourceIDs []string) (map[string][]accmodel.VisibilityGrant, error) {
	result := make(map[string][]accmodel.VisibilityGrant)
	if len(resourceIDs) == 0 {
		return result, nil
	}
	rows, err := s.grantRepository.ListByResources(resourceType.Value(), resourceIDs)
	if err != nil {
		return nil, err
	}
	for _, r := range rows {
		result[r.ResourceID] = append(result[r.ResourceID], toGrantModel(r))
	}
	return result, nil
}

func (s *AccessPolicyService) validateExplicitGrants(
	snapshot *accmodel.UserAccessSnapshot,
	grants []accmodel.VisibilityGrantInput,
) ([]accmodel.VisibilityGrantInput, error) {
	seen := make(map[string]bool, len(grants))
	normalized := make([]accmodel.VisibilityGrantInput, 0, len(grants))
	var deptIDsToCheck []string

	for _, g := range grants {
		if g.TargetType == "" {
			return nil, web.ErrUnprocessable("visibility_grant_invalid")
		}
		targetID := strings.TrimSpace(g.TargetID)
		if targetID == "" || len(targetID) > 64 {
			return nil, web.ErrUnprocessable("visibility_grant_target_invalid")
		}
		key := g.TargetType.Value() + ":" + targetID
		if seen[key] {
			return nil, web.ErrUnprocessable("visibility_grant_duplicate")
		}
		seen[key] = true

		switch g.TargetType {
		case accmodel.GrantTargetTypeRole:
			if snapshot.Role != secmodel.UserRoleSuperAdmin {
				return nil, web.ErrForbidden("visibility_grant_forbidden")
			}
			if _, err := secmodel.ParseUserRole(targetID); err != nil {
				return nil, web.ErrUnprocessable("visibility_grant_role_invalid")
			}
			normalized = append(normalized, accmodel.VisibilityGrantInput{
				TargetType:            accmodel.GrantTargetTypeRole,
				TargetID:              targetID,
				IncludeSubdepartments: false,
			})
		case accmodel.GrantTargetTypeDepartment:
			if snapshot.Role != secmodel.UserRoleSuperAdmin {
				if !snapshot.ManagedDepartmentIDs[targetID] {
					return nil, web.ErrForbidden("visibility_grant_forbidden")
				}
				if g.IncludeSubdepartments && !snapshot.SubtreeManagedDepartmentIDs[targetID] {
					return nil, web.ErrForbidden("visibility_grant_forbidden")
				}
			}
			deptIDsToCheck = append(deptIDsToCheck, targetID)
			normalized = append(normalized, accmodel.VisibilityGrantInput{
				TargetType:            accmodel.GrantTargetTypeDepartment,
				TargetID:              targetID,
				IncludeSubdepartments: g.IncludeSubdepartments,
			})
		default:
			return nil, web.ErrUnprocessable("visibility_grant_invalid")
		}
	}

	if len(deptIDsToCheck) > 0 {
		activeIDs, err := s.listActiveDepartmentIDs(deptIDsToCheck)
		if err != nil {
			return nil, err
		}
		for _, id := range deptIDsToCheck {
			if !activeIDs[id] {
				return nil, web.ErrUnprocessable("visibility_grant_department_not_found")
			}
		}
	}
	return normalized, nil
}

func (s *AccessPolicyService) loadActiveGrantDepartmentIDs(grants []accmodel.VisibilityGrant) (map[string]bool, error) {
	if len(grants) == 0 {
		return map[string]bool{}, nil
	}
	var deptIDs []string
	seen := map[string]bool{}
	for _, g := range grants {
		if g.TargetType == accmodel.GrantTargetTypeDepartment && !seen[g.TargetID] {
			seen[g.TargetID] = true
			deptIDs = append(deptIDs, g.TargetID)
		}
	}
	if len(deptIDs) == 0 {
		return map[string]bool{}, nil
	}
	return s.listActiveDepartmentIDs(deptIDs)
}

func (s *AccessPolicyService) listActiveDepartmentIDs(deptIDs []string) (map[string]bool, error) {
	active := map[string]bool{}
	if len(deptIDs) == 0 {
		return active, nil
	}
	rows, err := s.departmentRepository.ListActiveByIDs(deptIDs)
	if err != nil {
		return nil, err
	}
	for _, r := range rows {
		active[r.ID] = true
	}
	return active, nil
}

func toGrantModel(e accentity.ResourceVisibilityGrantEntity) accmodel.VisibilityGrant {
	return accmodel.VisibilityGrant{
		ID:                    e.ID,
		ResourceType:          accmodel.ResourceType(e.ResourceType),
		ResourceID:            e.ResourceID,
		TargetType:            accmodel.GrantTargetType(e.TargetType),
		TargetID:              e.TargetID,
		IncludeSubdepartments: e.IncludeSubdepartments,
		CreatedAt:             e.CreatedAt,
	}
}
