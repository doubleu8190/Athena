package web

import (
	"net/http"

	"github.com/gin-gonic/gin"
)

// HealthController 进程存活检查端点（不代表外部依赖已就绪）。
type HealthController struct{}

func NewHealthController() *HealthController {
	return &HealthController{}
}

func (h *HealthController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/health", h.CheckHealth)
}

func (h *HealthController) CheckHealth(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{"status": "ok"})
}
