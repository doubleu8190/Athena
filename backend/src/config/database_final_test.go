package config

import (
	"context"
	"testing"
)

func TestConfigDatabaseFinalEdges(t *testing.T) {
	var nilBundle *DBBundle
	nilBundle.Close()
	(&DBBundle{}).Close()

	if _, err := OpenDatabase(context.Background(), ""); err == nil {
		t.Fatal("expected error for empty database url")
	}
	if _, err := OpenDatabase(context.Background(), "postgres://invalid-host-that-does-not-exist:1/db?connect_timeout=1"); err == nil {
		t.Fatal("expected error for unreachable database")
	}
	if firstNonEmpty("", "   ", "val") != "val" || firstNonEmpty("", "  ") != "" {
		t.Fatal("firstNonEmpty unexpected")
	}
}
