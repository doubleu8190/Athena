package com.athena.graph.declarative;

import com.athena.graph.core.CompiledGraph;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

public final class GraphSpecModels {

    private GraphSpecModels() {
    }

    public enum DiagnosticSeverity {
        ERROR,
        WARNING
    }

    public record GraphDiagnostic(
            @JsonProperty("severity") DiagnosticSeverity severity,
            @JsonProperty("code") String code,
            @JsonProperty("message") String message,
            @JsonProperty("node_id") String nodeId,
            @JsonProperty("edge_id") String edgeId,
            @JsonProperty("json_pointer") String jsonPointer,
            @JsonProperty("field") String field) {

        public static GraphDiagnostic error(
                String code, String message, String nodeId, String edgeId, String jsonPointer, String field) {
            return new GraphDiagnostic(DiagnosticSeverity.ERROR, code, message, nodeId, edgeId, jsonPointer, field);
        }

        public static GraphDiagnostic warning(
                String code, String message, String nodeId, String edgeId, String jsonPointer, String field) {
            return new GraphDiagnostic(DiagnosticSeverity.WARNING, code, message, nodeId, edgeId, jsonPointer, field);
        }

        public Map<String, Object> toMap() {
            return Map.of(
                    "severity", severity.name(),
                    "code", code == null ? "" : code,
                    "message", message == null ? "" : message,
                    "node_id", nodeId == null ? "" : nodeId,
                    "edge_id", edgeId == null ? "" : edgeId,
                    "json_pointer", jsonPointer == null ? "" : jsonPointer,
                    "field", field == null ? "" : field);
        }
    }

    public record CompileResult(
            boolean valid,
            CompiledGraph compiledGraph,
            String irSha256,
            List<GraphDiagnostic> diagnostics) {

        public CompileResult {
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GraphSpec(
            @JsonProperty("schema_version") Integer schemaVersion,
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("entry_node") String entryNode,
            @JsonProperty("recursion_limit") Integer recursionLimit,
            @JsonProperty("channels") Map<String, ChannelSpec> channels,
            @JsonProperty("nodes") List<NodeSpec> nodes,
            @JsonProperty("edges") List<EdgeSpec> edges,
            @JsonProperty("policy") PolicySpec policy,
            @JsonProperty("ui_layout") Map<String, Object> uiLayout) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChannelSpec(
            @JsonProperty("type") String type,
            @JsonProperty("reducer") String reducer,
            @JsonProperty("mode") String mode,
            @JsonProperty("wait_for") List<String> waitFor,
            @JsonProperty("schema_version") Integer schemaVersion) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NodeSpec(
            @JsonProperty("id") String id,
            @JsonProperty("type") String type,
            @JsonProperty("label") String label,
            @JsonProperty("config") Map<String, Object> config,
            @JsonProperty("policy") PolicySpec policy,
            @JsonProperty("triggers") List<String> triggers) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EdgeSpec(
            @JsonProperty("id") String id,
            @JsonProperty("from") String from,
            @JsonProperty("to") String to,
            @JsonProperty("kind") String kind,
            @JsonProperty("condition") String condition,
            @JsonProperty("label") String label) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PolicySpec(
            @JsonProperty("allowed_tools") List<String> allowedTools,
            @JsonProperty("denied_tools") List<String> deniedTools,
            @JsonProperty("allowed_models") List<String> allowedModels,
            @JsonProperty("max_reasoning_effort") String maxReasoningEffort,
            @JsonProperty("budgets") BudgetsSpec budgets,
            @JsonProperty("data_boundary_prefixes") List<String> dataBoundaryPrefixes) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BudgetsSpec(
            @JsonProperty("max_supersteps") Integer maxSupersteps,
            @JsonProperty("max_tokens") Long maxTokens,
            @JsonProperty("max_fan_out") Integer maxFanOut,
            @JsonProperty("node_timeout_ms") Long nodeTimeoutMs) {
    }
}
