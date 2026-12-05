package controller

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"

	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	fileservice "athena-golang/src/file/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var fileErrOnce sync.Once

type fileErrDrv struct{}

func (fileErrDrv) Open(string) (driver.Conn, error) { return fileErrConn{}, nil }

type fileErrConn struct{}

func (fileErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (fileErrConn) Close() error                        { return nil }
func (fileErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (fileErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (fileErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (fileErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestSessionFileControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	fileErrOnce.Do(func() { sql.Register("file_ctl_err_pg", fileErrDrv{}) })
	sqlDB, _ := sql.Open("file_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), storage.NewObjectStorageService(config.StorageProperties{}))
	ctl := NewSessionFileController(svc)

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	routes := []struct{ method, path string }{
		{http.MethodPost, "/api/v1/sessions/s1/files"},
		{http.MethodGet, "/api/v1/sessions/s1/files"},
		{http.MethodGet, "/api/v1/sessions/s1/files/f1"},
		{http.MethodGet, "/api/v1/sessions/s1/files/f1/download"},
		{http.MethodGet, "/api/v1/sessions/s1/files/f1/preview"},
		{http.MethodGet, "/api/v1/sessions/s1/files/f1/content"},
	}
	for _, rt := range routes {
		req := httptest.NewRequest(rt.method, rt.path, nil)
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s expected 401, got %d", rt.method, rt.path, w.Code)
		}
	}
	withAuth = true
	for _, rt := range routes {
		req := httptest.NewRequest(rt.method, rt.path, nil)
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code < 400 {
			t.Fatalf("%s %s expected error, got %d", rt.method, rt.path, w.Code)
		}
	}
}
