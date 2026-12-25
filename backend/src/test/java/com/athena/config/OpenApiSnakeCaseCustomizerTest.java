package com.athena.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OpenApiSnakeCaseCustomizerTest {

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void renamesCamelCaseModelPropertiesRequiredAndNestedSchemas() {
        Schema nested = new ObjectSchema()
                .addProperty("expectedScriptSha256", new StringSchema())
                .addProperty("already_snake", new StringSchema());
        nested.setRequired(List.of("expectedScriptSha256"));
        ArraySchema array = new ArraySchema();
        array.setItems(nested);
        Schema root = new ObjectSchema()
                .addProperty("requestId", new StringSchema())
                .addProperty("approvals", array)
                .addProperty("already_snake", new StringSchema());
        root.setRequired(List.of("requestId", "approvals", "already_snake"));
        root.setDiscriminator(new io.swagger.v3.oas.models.media.Discriminator().propertyName("requestId"));
        OpenAPI openApi = new OpenAPI()
                .components(new Components().addSchemas("RunInteractionsSubmitRequest", root));

        new OpenApiSnakeCaseCustomizer().customise(openApi);

        Schema normalized = openApi.getComponents().getSchemas().get("RunInteractionsSubmitRequest");
        assertNotNull(normalized);
        assertEquals(
                Set.of("request_id", "approvals", "already_snake"),
                normalized.getProperties().keySet());
        assertEquals(
                Set.of("request_id", "approvals", "already_snake"),
                Set.copyOf(normalized.getRequired()));
        assertEquals("request_id", normalized.getDiscriminator().getPropertyName());
        Schema normalizedArray = (Schema) normalized.getProperties().get("approvals");
        Schema normalizedNested = (Schema) normalizedArray.getItems();
        assertEquals(
                Set.of("expected_script_sha256", "already_snake"),
                normalizedNested.getProperties().keySet());
        assertEquals(List.of("expected_script_sha256"), normalizedNested.getRequired());
        assertTrue(normalized.getProperties().containsKey("request_id"));
        assertFalse(normalized.getProperties().containsKey("requestId"));
        Map<String, Schema> nestedProperties = normalizedNested.getProperties();
        assertEquals("string", nestedProperties.get("expected_script_sha256").getType());
    }
}
