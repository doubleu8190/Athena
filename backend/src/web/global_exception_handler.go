package web

import (
	"errors"
	"log"
	"net/http"
	"strings"

	"github.com/gin-gonic/gin"
	"github.com/go-playground/validator/v10"
	"github.com/jackc/pgx/v5/pgconn"
	"gorm.io/gorm"
)

// WriteError 统一输出 {"detail": ...} 错误响应，对应 GlobalExceptionHandler。
func WriteError(c *gin.Context, err error) {
	if err == nil {
		return
	}
	var domainErr *DomainError
	if errors.As(err, &domainErr) {
		var detail any
		if domainErr.Field != "" || domainErr.MemberPath != "" {
			structured := map[string]string{"code": domainErr.Code}
			if domainErr.Field != "" {
				structured["field"] = domainErr.Field
			}
			if domainErr.MemberPath != "" {
				structured["member_path"] = domainErr.MemberPath
			}
			detail = structured
		} else {
			detail = domainErr.Code
		}
		c.JSON(domainErr.Status, gin.H{"detail": detail})
		return
	}

	var valErrs validator.ValidationErrors
	if errors.As(err, &valErrs) {
		safeErrors := make([]map[string]any, 0, len(valErrs))
		for _, fe := range valErrs {
			safeErrors = append(safeErrors, map[string]any{
				"loc":  []string{"body", fe.Field()},
				"msg":  "validation_error",
				"type": "value_error",
			})
		}
		c.JSON(http.StatusUnprocessableEntity, gin.H{"detail": safeErrors})
		return
	}

	if isDatabaseUnavailable(err) && isAPIV1Path(c.Request.URL.Path) {
		log.Printf("database_unavailable path=%s err=%v", c.Request.URL.Path, err)
		c.JSON(http.StatusServiceUnavailable, gin.H{"detail": "database_unavailable"})
		return
	}

	log.Printf("internal_error path=%s err=%v", c.Request.URL.Path, err)
	c.JSON(http.StatusInternalServerError, gin.H{"detail": "internal_server_error"})
}

// WriteRequestInvalid 返回 422 request_invalid，对应 HttpMessageNotReadableException 等。
func WriteRequestInvalid(c *gin.Context) {
	c.JSON(http.StatusUnprocessableEntity, gin.H{"detail": "request_invalid"})
}

// RecoveryMiddleware 捕获 panic 并输出统一 JSON 错误。
func RecoveryMiddleware() gin.HandlerFunc {
	return func(c *gin.Context) {
		defer func() {
			if rec := recover(); rec != nil {
				if err, ok := rec.(error); ok {
					WriteError(c, err)
				} else {
					log.Printf("panic_recovered path=%s panic=%v", c.Request.URL.Path, rec)
					c.JSON(http.StatusInternalServerError, gin.H{"detail": "internal_server_error"})
				}
				c.Abort()
			}
		}()
		c.Next()
	}
}

func isAPIV1Path(path string) bool {
	return path == "/api/v1" || strings.HasPrefix(path, "/api/v1/")
}

func isDatabaseUnavailable(err error) bool {
	if errors.Is(err, gorm.ErrInvalidDB) {
		return true
	}
	var pgErr *pgconn.ConnectError
	return errors.As(err, &pgErr)
}
