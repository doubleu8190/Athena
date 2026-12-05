package entity

import (
	"testing"

	accmodel "athena-golang/src/access/model"
)

func TestMcpEntities(t *testing.T) {
	dept := "d1"
	srv := &McpServerEntity{ID: "s1", VisibilityScope: "department", OwnerDepartmentID: &dept}
	if srv.TableName() != "mcp_servers" {
		t.Fatalf("unexpected table name")
	}
	target := srv.ToAccessTarget()
	if target.ResourceType != accmodel.ResourceTypeMCPServer || target.ResourceID != "s1" || target.OwnerDepartmentID != "d1" {
		t.Fatalf("ToAccessTarget unexpected: %+v", target)
	}
	if (McpToolEntity{}).TableName() != "mcp_tools" {
		t.Fatalf("unexpected tool table name")
	}
}
