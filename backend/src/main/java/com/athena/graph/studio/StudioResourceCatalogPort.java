package com.athena.graph.studio;

import java.util.List;
import java.util.Map;

/**
 * Studio 图编排器可引用的外部资源目录查询 SPI，隔离模型配置、提示词版本与工具提供方查询依赖。
 */
public interface StudioResourceCatalogPort {

    StudioResourceCatalogPort EMPTY = new StudioResourceCatalogPort() {
        @Override
        public List<Map<String, Object>> listModelProfiles() {
            return List.of();
        }

        @Override
        public List<Map<String, Object>> listPromptVersions() {
            return List.of();
        }

        @Override
        public List<Map<String, Object>> listTools() {
            return List.of();
        }
    };

    List<Map<String, Object>> listModelProfiles();

    List<Map<String, Object>> listPromptVersions();

    List<Map<String, Object>> listTools();
}
