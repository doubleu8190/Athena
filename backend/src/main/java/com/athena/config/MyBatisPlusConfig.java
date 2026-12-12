package com.athena.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.type.TypeHandlerRegistry;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import com.athena.config.typehandler.JsonNodeTypeHandler;
import com.athena.config.typehandler.JsonbListTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;

/**
 * MyBatis-Plus 配置：注册 PostgreSQL 分页拦截器及 JSONB TypeHandler。
 */
@Configuration
@MapperScan(basePackages = "com.athena", annotationClass = Mapper.class)
public class MyBatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));
        return interceptor;
    }

    @Bean
    public ConfigurationCustomizer mybatisConfigurationCustomizer() {
        return configuration -> {
            configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
            TypeHandlerRegistry registry = configuration.getTypeHandlerRegistry();
            registry.register(JsonbMapTypeHandler.class);
            registry.register(JsonbListTypeHandler.class);
            registry.register(JsonNodeTypeHandler.class);
            registry.register(StringListJsonbTypeHandler.class);
        };
    }
}
