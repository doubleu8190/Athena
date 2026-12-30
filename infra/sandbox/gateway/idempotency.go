package main

import (
	"container/list"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	defaultIdempotencyTTL        = 7 * 24 * time.Hour
	defaultIdempotencyMaxEntries = 4096
	defaultIdempotencyMaxBytes   = 256 * 1024 * 1024
	maxIdempotencyKeyLength      = 256
	idempotencyStoreFileSuffix   = ".json"
	idempotencyStoreFilePattern  = ".idempotency-*.tmp"
)

type idempotencyLookup int

const (
	idempotencyOwned idempotencyLookup = iota
	idempotencyReplayed
	idempotencyWaiting
	idempotencyConflict
)

type idempotencyEntry struct {
	key           string
	fingerprint   string
	done          chan struct{}
	response      ExecuteResponse
	hasInlineResp bool
	sizeBytes     int64
	completed     bool
	expiresAt     time.Time
	lruElem       *list.Element
}

type idempotencyRecord struct {
	Key         string          `json:"key"`
	Fingerprint string          `json:"fingerprint"`
	Response    ExecuteResponse `json:"response"`
	ExpiresAt   time.Time       `json:"expires_at"`
}

type idempotencyReservation struct {
	State    idempotencyLookup
	Response *ExecuteResponse
	Wait     <-chan struct{}
	Token    *idempotencyEntry
}

// IdempotencyStore keeps completed sandbox execution metadata bounded by entry
// count and byte budget with LRU eviction. When a persistence directory is
// configured, response payloads are persisted and loaded on demand from disk.
type IdempotencyStore struct {
	mu         sync.Mutex
	dir        string
	ttl        time.Duration
	maxEntries int
	maxBytes   int64
	totalBytes int64
	now        func() time.Time
	entries    map[string]*idempotencyEntry
	lru        *list.List
	metrics    *GatewayMetrics
}

func NewIdempotencyStore(dir string, ttl time.Duration) *IdempotencyStore {
	return NewIdempotencyStoreWithOptions(
		dir,
		ttl,
		defaultIdempotencyMaxEntries,
		defaultIdempotencyMaxBytes,
		nil,
	)
}

func NewIdempotencyStoreWithOptions(
	dir string,
	ttl time.Duration,
	maxEntries int,
	maxBytes int64,
	metrics *GatewayMetrics,
) *IdempotencyStore {
	if ttl <= 0 {
		ttl = defaultIdempotencyTTL
	}
	if maxEntries <= 0 {
		maxEntries = defaultIdempotencyMaxEntries
	}
	if maxBytes <= 0 {
		maxBytes = defaultIdempotencyMaxBytes
	}
	store := &IdempotencyStore{
		dir:        strings.TrimSpace(dir),
		ttl:        ttl,
		maxEntries: maxEntries,
		maxBytes:   maxBytes,
		now:        time.Now,
		entries:    make(map[string]*idempotencyEntry),
		lru:        list.New(),
		metrics:    metrics,
	}
	if store.dir != "" {
		store.load()
	}
	return store
}

func (s *IdempotencyStore) Begin(key, fingerprint string) idempotencyReservation {
	s.mu.Lock()
	now := s.now()
	entry := s.entries[key]
	if entry != nil && !entry.expiresAt.IsZero() && !now.Before(entry.expiresAt) {
		s.removeEntryLocked(entry)
		s.mu.Unlock()
		s.removeFile(key)
		s.mu.Lock()
		entry = s.entries[key]
	}
	if entry == nil {
		entry = &idempotencyEntry{
			key:         key,
			fingerprint: fingerprint,
			done:        make(chan struct{}),
		}
		s.entries[key] = entry
		s.mu.Unlock()
		return idempotencyReservation{State: idempotencyOwned, Token: entry}
	}
	if entry.fingerprint != fingerprint {
		s.mu.Unlock()
		return idempotencyReservation{State: idempotencyConflict}
	}
	if entry.completed {
		s.touchLRULocked(entry)
		if entry.hasInlineResp {
			cached := entry.response
			s.mu.Unlock()
			return idempotencyReservation{State: idempotencyReplayed, Response: &cached}
		}
		dir := s.dir
		s.mu.Unlock()

		record, ok := readIdempotencyRecord(idempotencyFilePath(dir, key))
		if ok && record.Fingerprint == fingerprint && record.ExpiresAt.After(now) {
			cached := record.Response
			return idempotencyReservation{State: idempotencyReplayed, Response: &cached}
		}
		// Disk record disappeared or was corrupted; replace it and allow re-execution.
		s.mu.Lock()
		if current := s.entries[key]; current == entry {
			s.removeEntryLocked(entry)
		}
		replacement := &idempotencyEntry{
			key:         key,
			fingerprint: fingerprint,
			done:        make(chan struct{}),
		}
		s.entries[key] = replacement
		s.mu.Unlock()
		s.removeFile(key)
		return idempotencyReservation{State: idempotencyOwned, Token: replacement}
	}
	wait := entry.done
	s.mu.Unlock()
	return idempotencyReservation{State: idempotencyWaiting, Wait: wait}
}

func (s *IdempotencyStore) Complete(
	token *idempotencyEntry,
	key,
	fingerprint string,
	response ExecuteResponse,
) {
	if token == nil {
		return
	}
	s.mu.Lock()
	current, ok := s.entries[key]
	if !ok || current != token || token.completed {
		s.mu.Unlock()
		return
	}
	expiresAt := s.now().Add(s.ttl)
	dir := s.dir
	s.mu.Unlock()

	record := idempotencyRecord{
		Key:         key,
		Fingerprint: fingerprint,
		Response:    response,
		ExpiresAt:   expiresAt,
	}
	raw, marshalErr := json.Marshal(record)
	sizeBytes := int64(len(raw))
	hasInlineResp := true
	if dir != "" {
		if marshalErr != nil {
			s.metrics.IncIdempotencyPersistFailure()
			log.Printf(
				"sandbox_idempotency_persist_failed key_hash=%s err=%v",
				idempotencyKeyHash(key),
				marshalErr,
			)
		} else if persistErr := persistIdempotencyBytes(dir, key, raw); persistErr != nil {
			s.metrics.IncIdempotencyPersistFailure()
			log.Printf(
				"sandbox_idempotency_persist_failed key_hash=%s err=%v",
				idempotencyKeyHash(key),
				persistErr,
			)
		} else {
			hasInlineResp = false
		}
	}

	s.mu.Lock()
	current, ok = s.entries[key]
	if !ok || current != token || token.completed {
		s.mu.Unlock()
		return
	}
	token.fingerprint = fingerprint
	token.completed = true
	token.expiresAt = expiresAt
	token.sizeBytes = sizeBytes
	token.hasInlineResp = hasInlineResp
	if hasInlineResp {
		token.response = response
	} else {
		token.response = ExecuteResponse{}
	}
	s.totalBytes += sizeBytes
	s.touchLRULocked(token)
	evicted := s.evictOverflowLocked()
	close(token.done)
	s.mu.Unlock()

	for _, evictedKey := range evicted {
		s.removeFile(evictedKey)
	}
}

func (s *IdempotencyStore) Abort(token *idempotencyEntry, key string) {
	if token == nil {
		return
	}
	s.mu.Lock()
	current, ok := s.entries[key]
	if ok && current == token && !token.completed {
		delete(s.entries, key)
		close(token.done)
	}
	s.mu.Unlock()
}

func (s *IdempotencyStore) PurgeExpired() int {
	now := s.now()
	s.mu.Lock()
	expired := make([]string, 0)
	for key, entry := range s.entries {
		if !entry.completed || entry.expiresAt.IsZero() || now.Before(entry.expiresAt) {
			continue
		}
		s.removeEntryLocked(entry)
		expired = append(expired, key)
	}
	s.mu.Unlock()
	for _, key := range expired {
		s.removeFile(key)
	}
	return len(expired)
}

func (s *IdempotencyStore) touchLRULocked(entry *idempotencyEntry) {
	if entry.lruElem != nil {
		s.lru.MoveToBack(entry.lruElem)
		return
	}
	entry.lruElem = s.lru.PushBack(entry)
}

func (s *IdempotencyStore) removeEntryLocked(entry *idempotencyEntry) {
	delete(s.entries, entry.key)
	if entry.lruElem != nil {
		s.lru.Remove(entry.lruElem)
		entry.lruElem = nil
	}
	if entry.completed {
		s.totalBytes -= entry.sizeBytes
		if s.totalBytes < 0 {
			s.totalBytes = 0
		}
	}
}

func (s *IdempotencyStore) evictOverflowLocked() []string {
	var evicted []string
	for s.lru.Len() > 0 && (len(s.entries) > s.maxEntries || s.totalBytes > s.maxBytes) {
		front := s.lru.Front()
		if front == nil {
			break
		}
		victim, ok := front.Value.(*idempotencyEntry)
		if !ok {
			s.lru.Remove(front)
			continue
		}
		s.removeEntryLocked(victim)
		evicted = append(evicted, victim.key)
	}
	return evicted
}

func (s *IdempotencyStore) load() {
	dirEntries, err := os.ReadDir(s.dir)
	if err != nil {
		if os.IsNotExist(err) {
			if mkErr := os.MkdirAll(s.dir, 0o700); mkErr != nil {
				log.Printf("sandbox_idempotency_dir_unavailable dir=%s err=%v", s.dir, mkErr)
			}
			return
		}
		log.Printf("sandbox_idempotency_load_failed dir=%s err=%v", s.dir, err)
		return
	}
	now := s.now()
	var evicted []string
	s.mu.Lock()
	for _, dirEntry := range dirEntries {
		if dirEntry.IsDir() || !strings.HasSuffix(dirEntry.Name(), idempotencyStoreFileSuffix) {
			continue
		}
		fullPath := filepath.Join(s.dir, dirEntry.Name())
		info, statErr := dirEntry.Info()
		var sizeBytes int64
		if statErr == nil {
			sizeBytes = info.Size()
		}
		record, ok := readIdempotencyMetadata(fullPath)
		if !ok || !record.ExpiresAt.After(now) {
			_ = os.Remove(fullPath)
			continue
		}
		done := make(chan struct{})
		close(done)
		entry := &idempotencyEntry{
			key:           record.Key,
			fingerprint:   record.Fingerprint,
			done:          done,
			hasInlineResp: false,
			sizeBytes:     sizeBytes,
			completed:     true,
			expiresAt:     record.ExpiresAt,
		}
		if prev := s.entries[record.Key]; prev != nil {
			s.removeEntryLocked(prev)
		}
		s.entries[record.Key] = entry
		s.totalBytes += sizeBytes
		s.touchLRULocked(entry)
	}
	evicted = s.evictOverflowLocked()
	s.mu.Unlock()
	for _, key := range evicted {
		s.removeFile(key)
	}
}

func (s *IdempotencyStore) removeFile(key string) {
	if s.dir == "" {
		return
	}
	if err := os.Remove(idempotencyFilePath(s.dir, key)); err != nil && !os.IsNotExist(err) {
		log.Printf("sandbox_idempotency_cleanup_failed key_hash=%s err=%v", idempotencyKeyHash(key), err)
	}
}

type idempotencyMetadata struct {
	Key         string    `json:"key"`
	Fingerprint string    `json:"fingerprint"`
	ExpiresAt   time.Time `json:"expires_at"`
}

func readIdempotencyMetadata(path string) (idempotencyMetadata, bool) {
	raw, err := os.ReadFile(path)
	if err != nil {
		log.Printf("sandbox_idempotency_read_failed path=%s err=%v", path, err)
		return idempotencyMetadata{}, false
	}
	var meta idempotencyMetadata
	if err := json.Unmarshal(raw, &meta); err != nil || meta.Key == "" || meta.Fingerprint == "" {
		log.Printf("sandbox_idempotency_record_invalid path=%s", path)
		return idempotencyMetadata{}, false
	}
	return meta, true
}

func readIdempotencyRecord(path string) (idempotencyRecord, bool) {
	raw, err := os.ReadFile(path)
	if err != nil {
		log.Printf("sandbox_idempotency_read_failed path=%s err=%v", path, err)
		return idempotencyRecord{}, false
	}
	var record idempotencyRecord
	if err := json.Unmarshal(raw, &record); err != nil || record.Key == "" || record.Fingerprint == "" {
		log.Printf("sandbox_idempotency_record_invalid path=%s", path)
		return idempotencyRecord{}, false
	}
	return record, true
}

func persistIdempotencyBytes(dir, key string, raw []byte) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmpFile, err := os.CreateTemp(dir, idempotencyStoreFilePattern)
	if err != nil {
		return err
	}
	tmpName := tmpFile.Name()
	cleanup := func() {
		_ = os.Remove(tmpName)
	}
	if _, err := tmpFile.Write(raw); err != nil {
		_ = tmpFile.Close()
		cleanup()
		return err
	}
	if err := tmpFile.Sync(); err != nil {
		_ = tmpFile.Close()
		cleanup()
		return err
	}
	if err := tmpFile.Close(); err != nil {
		cleanup()
		return err
	}
	if err := os.Chmod(tmpName, 0o600); err != nil {
		cleanup()
		return err
	}
	target := idempotencyFilePath(dir, key)
	if err := os.Rename(tmpName, target); err != nil {
		cleanup()
		return err
	}
	if dirHandle, openErr := os.Open(dir); openErr == nil {
		_ = dirHandle.Sync()
		_ = dirHandle.Close()
	}
	return nil
}

func idempotencyFilePath(dir, key string) string {
	return filepath.Join(dir, idempotencyKeyHash(key)+idempotencyStoreFileSuffix)
}

func idempotencyKeyHash(key string) string {
	sum := sha256.Sum256([]byte(key))
	return hex.EncodeToString(sum[:])
}

func resolveIdempotencyKey(headerValue, bodyValue string) string {
	key := strings.TrimSpace(headerValue)
	if key == "" {
		key = strings.TrimSpace(bodyValue)
	}
	return key
}

func isValidIdempotencyKey(key string) bool {
	if key == "" || len(key) > maxIdempotencyKeyLength {
		return false
	}
	for i := 0; i < len(key); i++ {
		if key[i] < 0x21 || key[i] > 0x7e {
			return false
		}
	}
	return true
}

func executeRequestFingerprint(req ExecuteRequest) string {
	normalized := req
	normalized.ExecutionID = ""
	normalized.IdempotencyKey = ""
	raw, err := json.Marshal(normalized)
	if err != nil {
		raw = []byte(fmt.Sprintf("%#v", normalized))
	}
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}
