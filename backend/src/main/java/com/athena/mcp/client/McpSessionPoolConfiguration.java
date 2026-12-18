package com.athena.mcp.client;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(McpSessionPoolProperties.class)
public class McpSessionPoolConfiguration {
}
