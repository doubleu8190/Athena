package entity

// UserDepartment 对应 user_departments 表。
type UserDepartment struct {
	UserID       string `gorm:"column:user_id;primaryKey;type:varchar(128)"`
	DepartmentID string `gorm:"column:department_id;primaryKey;type:varchar(64)"`
	IsPrimary    bool   `gorm:"column:is_primary;not null;default:false"`
}

func (UserDepartment) TableName() string { return "user_departments" }
