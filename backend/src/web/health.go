package web

import (
	"net/http"

	"github.com/gin-gonic/gin"
)

// HealthResponse 存活检查响应（不代表外部依赖已就绪）。
type HealthResponse struct {
	Status string `json:"status"`
}

// NewRouter 构建 Gin HTTP 路由引擎（当前阶段注册 /health）。
func NewRouter() *gin.Engine {
	r := gin.New()
	r.Use(gin.Recovery())
	RegisterHealthRoutes(r)
	return r
}

// RegisterHealthRoutes 注册进程存活探针接口。
func RegisterHealthRoutes(r gin.IRoutes) {
	r.GET("/health", func(c *gin.Context) {
		c.JSON(http.StatusOK, HealthResponse{Status: "ok"})
	})
}
