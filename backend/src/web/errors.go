package web

import (
	"errors"
	"log"
	"net/http"

	"github.com/gin-gonic/gin"

	"athena-golang/src/common"
	"athena-golang/src/org/client"
)

// WriteError 将领域错误与外部传输错误统一映射为与 FastAPI 一致的 JSON 错误响应。
func WriteError(c *gin.Context, err error) {
	if err == nil {
		return
	}
	if de, ok := common.AsDomainError(err); ok {
		c.AbortWithStatusJSON(de.HTTPStatus, gin.H{"detail": de.DetailPayload()})
		return
	}
	var fe *feishu.FeishuError
	if errors.As(err, &fe) {
		c.AbortWithStatusJSON(http.StatusBadGateway, gin.H{"detail": "feishu_sync_failed"})
		return
	}
	log.Printf("internal error path=%s err=%v", c.Request.URL.Path, err)
	c.AbortWithStatusJSON(http.StatusInternalServerError, gin.H{"detail": "internal_server_error"})
}

// WriteSafeValidationError 统一输出脱敏 422 校验错误（绝不回显请求参数原始值）。
func WriteSafeValidationError(c *gin.Context, code string) {
	if code == "" {
		code = "request_invalid"
	}
	c.AbortWithStatusJSON(http.StatusUnprocessableEntity, gin.H{"detail": code})
}
