package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ThreadMapper extends BaseMapper<ThreadEntity> {
}
