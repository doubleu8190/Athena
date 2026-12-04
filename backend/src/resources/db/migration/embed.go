package migrations

import "embed"

// FS 内嵌全部 SQL 迁移脚本，供 golang-migrate 离线或容器内直接执行。
//
//go:embed *.sql
var FS embed.FS
