package com.athena.config;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.Encoding;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.stereotype.Component;

/**
 * 将运行时 OpenAPI 文档中的模型属性名、必填列表与判别器字段名统一为 snake_case。
 */
@Component
public class OpenApiSnakeCaseCustomizer implements OpenApiCustomizer {

    private static final PropertyNamingStrategies.SnakeCaseStrategy SNAKE_CASE =
            (PropertyNamingStrategies.SnakeCaseStrategy) PropertyNamingStrategies.SNAKE_CASE;

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi == null) {
            return;
        }
        normalizeComponents(openApi.getComponents());
        if (openApi.getPaths() != null) {
            openApi.getPaths().values().forEach(this::normalizePathItem);
        }
    }

    private void normalizeComponents(Components components) {
        if (components == null) {
            return;
        }
        if (components.getSchemas() != null) {
            components.getSchemas().values().forEach(this::normalizeSchema);
        }
        if (components.getParameters() != null) {
            components.getParameters().values().forEach(this::normalizeParameter);
        }
        if (components.getHeaders() != null) {
            components.getHeaders().values().forEach(this::normalizeHeader);
        }
        if (components.getRequestBodies() != null) {
            components.getRequestBodies().values().forEach(this::normalizeRequestBody);
        }
        if (components.getResponses() != null) {
            components.getResponses().values().forEach(this::normalizeResponse);
        }
    }

    private void normalizePathItem(PathItem pathItem) {
        if (pathItem == null) {
            return;
        }
        if (pathItem.getParameters() != null) {
            pathItem.getParameters().forEach(this::normalizeParameter);
        }
        pathItem.readOperations().forEach(operation -> {
            if (operation.getParameters() != null) {
                operation.getParameters().forEach(this::normalizeParameter);
            }
            normalizeRequestBody(operation.getRequestBody());
            if (operation.getResponses() != null) {
                operation.getResponses().values().forEach(this::normalizeResponse);
            }
        });
    }

    private void normalizeParameter(Parameter parameter) {
        if (parameter == null) {
            return;
        }
        normalizeSchema(parameter.getSchema());
        normalizeContent(parameter.getContent());
    }

    private void normalizeHeader(Header header) {
        if (header == null) {
            return;
        }
        normalizeSchema(header.getSchema());
        normalizeContent(header.getContent());
    }

    private void normalizeRequestBody(RequestBody requestBody) {
        if (requestBody != null) {
            normalizeContent(requestBody.getContent());
        }
    }

    private void normalizeResponse(ApiResponse response) {
        if (response == null) {
            return;
        }
        normalizeContent(response.getContent());
        if (response.getHeaders() != null) {
            response.getHeaders().values().forEach(this::normalizeHeader);
        }
    }

    private void normalizeContent(Content content) {
        if (content == null) {
            return;
        }
        for (MediaType mediaType : content.values()) {
            if (mediaType == null) {
                continue;
            }
            normalizeSchema(mediaType.getSchema());
            if (mediaType.getEncoding() != null) {
                for (Encoding encoding : mediaType.getEncoding().values()) {
                    if (encoding != null && encoding.getHeaders() != null) {
                        encoding.getHeaders().values().forEach(this::normalizeHeader);
                    }
                }
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void normalizeSchema(Schema schema) {
        if (schema == null) {
            return;
        }
        Map<String, Schema> properties = schema.getProperties();
        if (properties != null && !properties.isEmpty()) {
            Map<String, Schema> renamed = new LinkedHashMap<>();
            for (Map.Entry<String, Schema> entry : properties.entrySet()) {
                renameProperty(renamed, snakeCase(entry.getKey()), entry.getValue());
                normalizeSchema(entry.getValue());
            }
            schema.setProperties(renamed);
        }
        if (schema.getRequired() != null) {
            List<String> required = new ArrayList<>(schema.getRequired().size());
            for (Object rawName : schema.getRequired()) {
                String name = (String) rawName;
                String normalized = snakeCase(name);
                if (!required.contains(normalized)) {
                    required.add(normalized);
                }
            }
            schema.setRequired(required);
        }
        if (schema.getDiscriminator() != null && schema.getDiscriminator().getPropertyName() != null) {
            schema.getDiscriminator().setPropertyName(snakeCase(schema.getDiscriminator().getPropertyName()));
        }
        normalizeSchema(schema.getItems());
        if (schema.getAdditionalProperties() instanceof Schema additional) {
            normalizeSchema(additional);
        }
        normalizeSchemaList(schema.getAllOf());
        normalizeSchemaList(schema.getAnyOf());
        normalizeSchemaList(schema.getOneOf());
        normalizeSchema(schema.getNot());
    }

    @SuppressWarnings("rawtypes")
    private void normalizeSchemaList(List<Schema> schemas) {
        if (schemas != null) {
            schemas.forEach(this::normalizeSchema);
        }
    }

    @SuppressWarnings("rawtypes")
    private static void renameProperty(Map<String, Schema> target, String name, Schema value) {
        target.putIfAbsent(name, value);
    }

    private static String snakeCase(String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }
        return SNAKE_CASE.translate(name);
    }
}
