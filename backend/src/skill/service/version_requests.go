package service

import (
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"athena-golang/src/common"
	"athena-golang/src/config/typehandler"
	skillentity "athena-golang/src/skill/entity"
	skillrepository "athena-golang/src/skill/repository"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

type versionRequest struct {
	operation, key, actorID, targetID, fingerprint string
}

func newVersionRequest(operation, key, actorID, targetID string, payload ...any) (versionRequest, error) {
	key = strings.TrimSpace(key)
	if key == "" || len(key) > 128 {
		return versionRequest{}, web.ErrUnprocessable("idempotency_key_invalid")
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return versionRequest{}, err
	}
	return versionRequest{operation, key, actorID, targetID, common.SHA256HexBytes(raw)}, nil
}

// serialize keeps lookup and insert atomic for retries, including simultaneous creates.
func (r versionRequest) serialize(tx *gorm.DB) error {
	return tx.Exec("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
		r.actorID+"|"+r.operation+"|"+r.key).Error
}

func (r versionRequest) find(repository *skillrepository.SkillVersionRepository) (*skillentity.SkillVersionEntity, error) {
	ver, err := repository.FindByIdempotency(r.operation, r.key, r.actorID)
	if err != nil || ver == nil {
		return ver, err
	}
	target := ""
	if ver.RequestTargetSkillID != nil {
		target = *ver.RequestTargetSkillID
	}
	if target != r.targetID || ver.RequestFingerprint == nil || *ver.RequestFingerprint != r.fingerprint {
		return nil, web.ErrConflict("idempotency_key_conflict")
	}
	return ver, nil
}

func (r versionRequest) apply(ver *skillentity.SkillVersionEntity) error {
	ver.RequestOperation = &r.operation
	ver.IdempotencyKey = &r.key
	ver.RequestFingerprint = &r.fingerprint
	if r.targetID != "" {
		ver.RequestTargetSkillID = &r.targetID
	}
	if ver.Label == nil || strings.TrimSpace(*ver.Label) == "" {
		label := fmt.Sprintf("v%d", ver.Ordinal)
		ver.Label = &label
	} else {
		label := strings.TrimSpace(*ver.Label)
		if utf8.RuneCountInString(label) > 64 || strings.ContainsFunc(label, unicode.IsControl) {
			return web.ErrUnprocessable("skill_version_label_invalid")
		}
		ver.Label = &label
	}
	if ver.PackageSHA256 == nil {
		hash := common.SHA256HexString(ver.Guide)
		ver.PackageSHA256 = &hash
	}
	ver.DependencyRequirements = typehandler.StringList{}
	if deps, ok := ver.Manifest["dependencies"].([]string); ok {
		ver.DependencyRequirements = deps
	}
	ver.DependencyCheck = typehandler.JSONMap{}
	if len(ver.DependencyRequirements) == 0 {
		ver.DependencyCheck = typehandler.JSONMap{
			"status": "satisfied", "items": []any{}, "checked_at": ver.CreatedAt,
			"python_version": "", "python_implementation": "",
		}
	}
	return nil
}

var nonSlugCharacters = regexp.MustCompile(`[^a-z0-9]+`)
var validSkillSlug = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{1,63}$`)

func resolveSkillSlug(slug, name, skillID string) (string, error) {
	slug = strings.TrimSpace(slug)
	if slug != "" {
		if !validSkillSlug.MatchString(slug) {
			return "", web.ErrUnprocessable("skill_slug_invalid")
		}
		return slug, nil
	}
	base := strings.Trim(nonSlugCharacters.ReplaceAllString(strings.ToLower(name), "-"), "-")
	if base == "" {
		base = "skill"
	}
	base = strings.TrimRight(base[:min(54, len(base))], "-")
	return base + "-" + skillID[len(skillID)-8:], nil
}
