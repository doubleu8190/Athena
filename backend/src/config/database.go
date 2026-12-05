package config

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"

	"athena-golang/migrations"

	"github.com/golang-migrate/migrate/v4"
	_ "github.com/golang-migrate/migrate/v4/database/postgres"
	"github.com/golang-migrate/migrate/v4/source/iofs"
	_ "github.com/jackc/pgx/v5/stdlib"
	"github.com/redis/go-redis/v9"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

// DBBundle 持有 GORM 实例与底层 sql.DB 连接池。
type DBBundle struct {
	Gorm  *gorm.DB
	SQLDB *sql.DB
}

func (b *DBBundle) Close() error {
	if b == nil || b.SQLDB == nil {
		return nil
	}
	return b.SQLDB.Close()
}

// OpenDatabase 初始化 PostgreSQL (pgx/v5) 与 GORM，对应 MyBatisPlusConfig / DataSource。
func OpenDatabase(ctx context.Context, dsn string) (*DBBundle, error) {
	if strings.TrimSpace(dsn) == "" {
		return nil, errors.New("database_url_missing")
	}
	gormDB, err := gorm.Open(postgres.Open(dsn), &gorm.Config{
		Logger:      logger.Default.LogMode(logger.Warn),
		NowFunc:     func() time.Time { return time.Now().UTC() },
		PrepareStmt: false,
	})
	if err != nil {
		return nil, fmt.Errorf("gorm open: %w", err)
	}
	sqlDB, err := gormDB.DB()
	if err != nil {
		return nil, fmt.Errorf("gorm sql.DB: %w", err)
	}
	sqlDB.SetMaxOpenConns(25)
	sqlDB.SetMaxIdleConns(10)
	sqlDB.SetConnMaxLifetime(30 * time.Minute)

	pingCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if err := sqlDB.PingContext(pingCtx); err != nil {
		_ = sqlDB.Close()
		return nil, fmt.Errorf("db ping: %w", err)
	}
	return &DBBundle{Gorm: gormDB, SQLDB: sqlDB}, nil
}

// RunMigrations 执行内嵌 SQL 数据库迁移（对应 Flyway）。
func RunMigrations(dsn string) error {
	if strings.TrimSpace(dsn) == "" {
		return errors.New("database_url_missing")
	}
	srcDriver, err := iofs.New(migrations.FS, ".")
	if err != nil {
		return fmt.Errorf("migrations iofs: %w", err)
	}
	m, err := migrate.NewWithSourceInstance("iofs", srcDriver, dsn)
	if err != nil {
		return fmt.Errorf("migrate init: %w", err)
	}
	defer func() {
		_, _ = m.Close()
	}()
	if err := m.Up(); err != nil && !errors.Is(err, migrate.ErrNoChange) {
		return fmt.Errorf("migrate up: %w", err)
	}
	return nil
}

// NewRedisClient 初始化 Redis 客户端（对应 RedisPubSubConfig）；URL 为空时返回 nil。
func NewRedisClient(ctx context.Context, redisURL string) (*redis.Client, error) {
	trimmed := strings.TrimSpace(redisURL)
	if trimmed == "" {
		return nil, nil
	}
	opts, err := redis.ParseURL(trimmed)
	if err != nil {
		return nil, fmt.Errorf("parse redis url: %w", err)
	}
	client := redis.NewClient(opts)
	pingCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if err := client.Ping(pingCtx).Err(); err != nil {
		_ = client.Close()
		return nil, fmt.Errorf("redis ping: %w", err)
	}
	return client, nil
}
