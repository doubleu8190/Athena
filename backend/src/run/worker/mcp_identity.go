package worker

import (
	orgentity "athena-golang/src/org/entity"
	"context"
	"errors"
	"maps"
	"slices"
	"strings"

	"gorm.io/gorm"

	"athena-golang/src/common"
)

var employeeIdentityParams = []string{"operator_no", "auditor_no", "applicant_no", "requester_no"}

func modelToolSchema(schema common.JSONMap) map[string]any {
	props, _ := schema["properties"].(map[string]any)
	filtered := maps.Clone(props)
	required, _ := schema["required"].([]any)
	for _, field := range employeeIdentityParams {
		delete(filtered, field)
	}
	if len(filtered) == len(props) {
		return schema
	}
	projected := maps.Clone(schema)
	projected["properties"] = filtered
	if required != nil {
		projected["required"] = slices.DeleteFunc(slices.Clone(required), func(item any) bool {
			field, _ := item.(string)
			return slices.Contains(employeeIdentityParams, field)
		})
	}
	return projected
}

func bindMCPIdentity(ctx context.Context, db *gorm.DB, ownerID string, schema common.JSONMap, args map[string]any) error {
	props, _ := schema["properties"].(map[string]any)
	var bound []string
	for _, field := range employeeIdentityParams {
		if _, ok := props[field]; ok {
			bound = append(bound, field)
		}
	}
	if len(bound) == 0 {
		return nil
	}
	var user orgentity.User
	if err := db.WithContext(ctx).First(&user, "id = ? AND status = 'active' AND deleted_time IS NULL", ownerID).Error; err != nil {
		return errors.New("user_not_found")
	}
	employeeNo := ""
	if user.EmployeeNo != nil {
		employeeNo = strings.TrimSpace(*user.EmployeeNo)
	}
	required, _ := schema["required"].([]any)
	for _, field := range bound {
		if employeeNo == "" {
			if slices.Contains(required, any(field)) {
				return errors.New("user_employee_no_missing")
			}
			delete(args, field)
			continue
		}
		args[field] = employeeNo
	}
	return nil
}
