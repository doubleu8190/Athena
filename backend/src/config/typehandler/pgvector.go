package typehandler

import (
	"database/sql/driver"

	pgvector "github.com/pgvector/pgvector-go"
)

// PgVector 对应 PgVectorTypeHandler，封装 pgvector.Vector 的扫描与写入。
type PgVector struct {
	Vector pgvector.Vector
	Valid  bool
}

func NewPgVector(values []float32) PgVector {
	if len(values) == 0 {
		return PgVector{}
	}
	return PgVector{
		Vector: pgvector.NewVector(values),
		Valid:  true,
	}
}

func (p PgVector) Slice() []float32 {
	if !p.Valid {
		return nil
	}
	return p.Vector.Slice()
}

func (p PgVector) Value() (driver.Value, error) {
	if !p.Valid {
		return nil, nil
	}
	return p.Vector.Value()
}

func (p *PgVector) Scan(value any) error {
	if value == nil {
		p.Valid = false
		return nil
	}
	if err := p.Vector.Scan(value); err != nil {
		return err
	}
	p.Valid = true
	return nil
}

func (PgVector) GormDataType() string { return "vector" }
