package config_test

import (
	config "athena-golang/src/config"
	"athena-golang/src/resources/db/migration"
	"regexp"
	"sort"
	"testing"
)

func TestAllModelsMatchSQLMigrationTables(t *testing.T) {
	models := config.AllModels()
	if len(models) != 39 {
		t.Fatalf("expected 39 models, got %d", len(models))
	}

	modelTables := make(map[string]struct{}, len(models))
	for _, m := range models {
		name := m.TableName()
		if _, dup := modelTables[name]; dup {
			t.Fatalf("duplicate model table name: %s", name)
		}
		modelTables[name] = struct{}{}
	}

	content, err := migrations.FS.ReadFile("000001_initial_schema.up.sql")
	if err != nil {
		t.Fatalf("read migration sql: %v", err)
	}
	re := regexp.MustCompile(`(?m)^CREATE TABLE ([a-z_]+) \(`)
	matches := re.FindAllStringSubmatch(string(content), -1)

	sqlTables := make(map[string]struct{}, len(matches))
	for _, m := range matches {
		sqlTables[m[1]] = struct{}{}
	}

	if len(sqlTables) != len(modelTables) {
		t.Fatalf("table count mismatch: sql=%d, models=%d", len(sqlTables), len(modelTables))
	}
	var missing []string
	for tbl := range sqlTables {
		if _, ok := modelTables[tbl]; !ok {
			missing = append(missing, tbl)
		}
	}
	sort.Strings(missing)
	if len(missing) > 0 {
		t.Fatalf("models missing tables: %v", missing)
	}
}
