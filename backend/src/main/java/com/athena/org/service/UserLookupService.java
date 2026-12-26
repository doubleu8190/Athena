package com.athena.org.service;

import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.UserStatus;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class UserLookupService {

    private final UserMapper userMapper;

    @Autowired
    public UserLookupService(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    public UserEntity findById(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return userMapper.selectById(userId);
    }

    @SuppressWarnings("null")
    public UserEntity findActiveById(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, userId)
                        .isNull(UserEntity::getDeletedAt));
    }

    public UserEntity lockByIdForUpdate(String userId) {
        return userMapper.selectByIdForUpdate(userId);
    }

    @SuppressWarnings("null")
    public List<UserEntity> findByIds(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>().in(UserEntity::getId, userIds));
    }

    @SuppressWarnings("null")
    public Set<String> findActiveUserIds(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        return userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .in(UserEntity::getId, userIds)
                        .isNull(UserEntity::getDeletedAt)
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE))
                .stream()
                .map(UserEntity::getId)
                .collect(Collectors.toSet());
    }

    @SuppressWarnings("null")
    public List<UserEntity> searchGrantableActiveUsers(
            Set<String> allowedUserIds, String keyword, int limit) {
        LambdaQueryWrapper<UserEntity> qw = new LambdaQueryWrapper<UserEntity>()
                .isNull(UserEntity::getDeletedAt)
                .eq(UserEntity::getStatus, UserStatus.ACTIVE);
        if (allowedUserIds != null) {
            qw.in(UserEntity::getId, allowedUserIds);
        }
        if (keyword != null && !keyword.isEmpty()) {
            qw.and(w -> w.like(UserEntity::getDisplayName, keyword)
                    .or()
                    .like(UserEntity::getEmail, keyword)
                    .or()
                    .like(UserEntity::getEmployeeNo, keyword)
                    .or()
                    .like(UserEntity::getId, keyword));
        }
        qw.orderByAsc(UserEntity::getDisplayName)
                .orderByAsc(UserEntity::getId)
                .last("LIMIT " + limit);
        return userMapper.selectList(qw);
    }
}
