package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GraphVersionMapper extends BaseMapper<GraphVersionEntity> {
}
