package web

import (
	"net/http"

	"github.com/gin-gonic/gin"
)

// HealthAPI 进程存活检查端点（不代表外部依赖已就绪）。
type HealthAPI struct{}

func NewHealthAPI() *HealthAPI {
	return &HealthAPI{}
}

func (h *HealthAPI) RegisterRoutes(r gin.IRoutes) {
	r.GET("/health", h.CheckHealth)
}

func (h *HealthAPI) CheckHealth(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{"status": "ok"})
}
