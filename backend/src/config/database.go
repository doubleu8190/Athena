package config

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/golang-migrate/migrate/v4"
	migratepg "github.com/golang-migrate/migrate/v4/database/postgres"
	"github.com/golang-migrate/migrate/v4/source/iofs"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"

	"athena-golang/src/resources/db/migration"
)

// Bundle 聚合 GORM 实例与底层 pgxpool/sql.DB，便于同时支持 ORM CRUD 与原生 pgx/pgvector 查询。
type Bundle struct {
	Gorm  *gorm.DB
	Pool  *pgxpool.Pool
	SQLDB *sql.DB
}

// Open 初始化 PostgreSQL 连接池与 GORM 实例。
func Open(ctx context.Context, cfg DatabaseSettings) (*Bundle, error) {
	if cfg.URL == "" {
		return nil, errors.New("ATHENA_DATABASE_URL is required")
	}
	poolCfg, err := pgxpool.ParseConfig(cfg.URL)
	if err != nil {
		return nil, fmt.Errorf("parse database url: %w", err)
	}
	maxConns := int32(cfg.PoolSize + cfg.MaxOverflow)
	if maxConns < 1 {
		maxConns = 5
	}
	poolCfg.MaxConns = maxConns
	poolCfg.MinConns = int32(min(cfg.PoolSize, int(maxConns)))

	pool, err := pgxpool.NewWithConfig(ctx, poolCfg)
	if err != nil {
		return nil, fmt.Errorf("open pgxpool: %w", err)
	}
	sqlDB := stdlib.OpenDBFromPool(pool)
	sqlDB.SetMaxOpenConns(int(maxConns))
	sqlDB.SetMaxIdleConns(cfg.PoolSize)
	sqlDB.SetConnMaxLifetime(30 * time.Minute)

	gormDB, err := gorm.Open(postgres.New(postgres.Config{
		Conn: sqlDB,
	}), &gorm.Config{
		Logger: logger.Default.LogMode(logger.Silent),
	})
	if err != nil {
		_ = sqlDB.Close()
		pool.Close()
		return nil, fmt.Errorf("open gorm: %w", err)
	}
	return &Bundle{
		Gorm:  gormDB,
		Pool:  pool,
		SQLDB: sqlDB,
	}, nil
}

// Close 释放数据库连接资源。
func (b *Bundle) Close() {
	if b == nil {
		return
	}
	if b.SQLDB != nil {
		_ = b.SQLDB.Close()
	}
	if b.Pool != nil {
		b.Pool.Close()
	}
}

// RunMigrations 使用内嵌 SQL 迁移脚本将数据库升级至最新版本。
func RunMigrations(databaseURL string) error {
	normalized := NormalizeDatabaseURL(databaseURL)
	if normalized == "" {
		return errors.New("ATHENA_DATABASE_URL is required")
	}
	if !strings.Contains(normalized, "sslmode=") {
		sep := "?"
		if strings.Contains(normalized, "?") {
			sep = "&"
		}
		normalized += sep + "sslmode=disable"
	}
	sqlDB, err := sql.Open("postgres", normalized)
	if err != nil {
		return fmt.Errorf("open migration db: %w", err)
	}
	defer sqlDB.Close()

	// 兼容从 Python Athena_v2 (Alembic) 迁移过的既有数据库：
	// 若业务表已存在但尚无 schema_migrations 表，则对齐版本号后再执行 Up。
	var hasSchemaMig, hasDepts, hasResultLabels bool
	_ = sqlDB.QueryRow(`SELECT to_regclass('public.schema_migrations') IS NOT NULL`).Scan(&hasSchemaMig)
	_ = sqlDB.QueryRow(`SELECT to_regclass('public.departments') IS NOT NULL`).Scan(&hasDepts)

	driver, err := migratepg.WithInstance(sqlDB, &migratepg.Config{})
	if err != nil {
		return fmt.Errorf("init migration driver: %w", err)
	}
	srcDriver, err := iofs.New(migrations.FS, ".")
	if err != nil {
		return fmt.Errorf("init migration source: %w", err)
	}
	m, err := migrate.NewWithInstance("iofs", srcDriver, "postgres", driver)
	if err != nil {
		return fmt.Errorf("create migrator: %w", err)
	}
	if !hasSchemaMig && hasDepts {
		_ = sqlDB.QueryRow(`
			SELECT EXISTS (
				SELECT 1 FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'mcp_tools' AND column_name = 'result_labels_json'
			)
		`).Scan(&hasResultLabels)
		if hasResultLabels {
			if err := m.Force(2); err != nil {
				return fmt.Errorf("force migration version 2: %w", err)
			}
		} else {
			if err := m.Force(1); err != nil {
				return fmt.Errorf("force migration version 1: %w", err)
			}
		}
	}
	if err := m.Up(); err != nil && !errors.Is(err, migrate.ErrNoChange) {
		return fmt.Errorf("apply migrations: %w", err)
	}
	return nil
}
