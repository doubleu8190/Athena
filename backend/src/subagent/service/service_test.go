package subagent

import "testing"

func TestValidateSlug(t *testing.T) {
	if got, err := ValidateSlug("finance-analyst"); err != nil || got != "finance-analyst" {
		t.Fatalf("expected valid slug, got %q err=%v", got, err)
	}
	for _, res := range []string{"main", "default", "admin", "athena"} {
		if _, err := ValidateSlug(res); err == nil {
			t.Fatalf("expected reserved slug %q to fail", res)
		}
	}
	if _, err := ValidateSlug("Bad Slug!"); err == nil {
		t.Fatal("expected invalid slug format to fail")
	}
}
