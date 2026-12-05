package com.athena.org.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

class MockOrgSeederTest {

    private AthenaProperties properties;
    private DepartmentMapper departmentMapper;
    private UserMapper userMapper;
    private UserDepartmentMapper userDepartmentMapper;
    private DeptAdminScopeMapper deptAdminScopeMapper;
    private MockOrgSeeder seeder;

    @BeforeEach
    void setUp() {
        properties = new AthenaProperties();
        departmentMapper = mock(DepartmentMapper.class);
        userMapper = mock(UserMapper.class);
        userDepartmentMapper = mock(UserDepartmentMapper.class);
        deptAdminScopeMapper = mock(DeptAdminScopeMapper.class);
        seeder = new MockOrgSeeder(
                properties, departmentMapper, userMapper, userDepartmentMapper, deptAdminScopeMapper);
    }

    @Test
    void run_skipsInProductionOrWhenAuthMockDisabled() {
        properties.setEnv("production");
        properties.setAuthMockEnabled(true);
        seeder.run(new DefaultApplicationArguments());
        verify(departmentMapper, never()).insert(any(DepartmentEntity.class));

        properties.setEnv("development");
        properties.setAuthMockEnabled(false);
        seeder.run(new DefaultApplicationArguments());
        verify(departmentMapper, never()).insert(any(DepartmentEntity.class));
    }

    @Test
    void run_seedsFiveDepartmentsSixUsersMembershipsAndTwoScopesWhenFresh() {
        properties.setEnv("development");
        properties.setAuthMockEnabled(true);
        when(departmentMapper.selectById(any())).thenReturn(null);
        when(departmentMapper.selectOne(any())).thenReturn(null);
        when(userMapper.selectById(any())).thenReturn(null);
        when(userDepartmentMapper.selectCount(any())).thenReturn(0L);
        when(deptAdminScopeMapper.selectCount(any())).thenReturn(0L);

        seeder.run(new DefaultApplicationArguments());

        verify(departmentMapper, times(5)).insert(any(DepartmentEntity.class));
        verify(userMapper, times(6)).insert(any(UserEntity.class));
        verify(userDepartmentMapper, times(6)).insert(any(UserDepartmentEntity.class));
        verify(deptAdminScopeMapper, times(2)).insert(any(DeptAdminScopeEntity.class));
    }

    @Test
    void seed_isIdempotentWhenEntitiesAlreadyExist() {
        when(departmentMapper.selectById(MockOrgSeeder.MOCK_DEPT_ROOT_ID)).thenReturn(new DepartmentEntity());
        when(departmentMapper.selectById(MockOrgSeeder.MOCK_DEPT_RD_ID)).thenReturn(null);
        when(departmentMapper.selectOne(any())).thenReturn(new DepartmentEntity());
        when(userMapper.selectById(any())).thenReturn(new UserEntity());

        seeder.seed();

        verify(departmentMapper, never()).insert(any(DepartmentEntity.class));
        verify(userMapper, never()).insert(any(UserEntity.class));
        verify(userDepartmentMapper, never()).insert(any(UserDepartmentEntity.class));
        verify(deptAdminScopeMapper, never()).insert(any(DeptAdminScopeEntity.class));
    }
}
