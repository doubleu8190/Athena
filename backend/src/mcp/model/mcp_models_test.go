package model

import (
	"testing"
	"time"

	"athena-golang/src/config/typehandler"
	"athena-golang/src/mcp/entity"
)

func TestMcpModels(t *testing.T) {
	if (StreamableHTTPConfig{}).TransportType() != "streamable_http" {
		t.Fatalf("TransportType mismatch")
	}
	if (StdioConfig{}).TransportType() != "stdio" {
		t.Fatalf("TransportType mismatch")
	}
	now := time.Now().UTC()
	for _, argsVal := range []any{[]string{"-a"}, []any{"-b"}, nil} {
		srv := &entity.McpServerEntity{
			ID:                "s1",
			Name:              "Srv",
			Transport:         "stdio",
			ConfigJSON:        typehandler.JSONMap{"command": "/bin/sh", "args": argsVal},
			SecretsCiphertext: []byte("enc"),
			ConfigVersion:     1,
			Enabled:           true,
			VisibilityScope:   "company",
			CreatedAt:         now,
			UpdatedAt:         now,
		}
		resp := McpServerResponseFromEntity(srv, nil, 2, map[string]string{"B": "val", "A": ""})
		if !resp.HasSecrets || len(resp.Secrets) != 2 || resp.Secrets[0].Name != "A" || resp.Secrets[0].HasValue || !resp.Secrets[1].HasValue || resp.ToolCount != 2 {
			t.Fatalf("McpServerResponseFromEntity unexpected: %+v", resp)
		}
	}
	tool := &entity.McpToolEntity{
		ID:              "t1",
		ServerID:        "s1",
		RemoteName:      "search",
		ModelName:       "mcp_s1_search",
		Description:     "desc",
		InputSchemaJSON: typehandler.JSONMap{"type": "object"},
		CreatedAt:       now,
	}
	tr := McpToolResponseFromEntity(tool)
	if tr.ID != "t1" || tr.RemoteName != "search" {
		t.Fatalf("McpToolResponseFromEntity unexpected: %+v", tr)
	}
}
