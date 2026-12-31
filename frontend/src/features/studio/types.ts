export type DiagnosticSeverity = "ERROR" | "WARNING";

export interface GraphDiagnostic {
  severity: DiagnosticSeverity;
  code: string;
  message: string;
  node_id: string;
  edge_id: string;
  json_pointer: string;
  field: string;
}

export interface ChannelSpec {
  type: "last_value" | "reducer" | "ephemeral" | "barrier";
  reducer?: string;
  mode?: "single" | "list";
  wait_for?: string[];
  schema_version?: number;
}

export interface NodeSpec {
  id: string;
  type: string;
  label?: string;
  config?: Record<string, unknown>;
  policy?: Record<string, unknown>;
  triggers?: string[];
}

export interface EdgeSpec {
  id?: string;
  from: string;
  to: string;
  kind?: "STATIC" | "CONDITIONAL";
  condition?: string;
  label?: string;
}

export interface GraphSpec {
  schema_version: number;
  slug: string;
  name: string;
  entry_node: string;
  recursion_limit?: number;
  channels?: Record<string, ChannelSpec>;
  nodes: NodeSpec[];
  edges: EdgeSpec[];
  policy?: Record<string, unknown>;
  ui_layout?: Record<string, unknown>;
}

export interface NodeCatalogEntry {
  type: string;
  label: string;
  category: string;
  description: string;
  default_config: Record<string, unknown>;
  config_fields: string[];
}

export interface StudioGraphTemplate {
  id: string;
  slug: string;
  name: string;
  description: string;
  spec: GraphSpec;
}

export interface StudioCatalogResponse {
  nodes: NodeCatalogEntry[];
  reducers: string[];
  channel_types: string[];
  published_graphs: Array<{
    id: string;
    slug: string;
    name: string;
    kind: "CODE" | "DECLARATIVE";
    active_version_id: string;
  }>;
  templates?: StudioGraphTemplate[];
  model_profiles?: Array<{
    id: string;
    name: string;
    model: string;
    is_default?: boolean;
  }>;
  prompt_versions?: Array<{
    id: string;
    kind: string;
    created_at: string;
  }>;
  tools?: Array<{
    provider: string;
    tool_kind: string;
  }>;
}

export interface StudioGraphSummary {
  id: string;
  slug: string;
  name: string;
  description: string;
  kind: "CODE" | "DECLARATIVE";
  active_version_id: string | null;
  has_draft: boolean;
  draft_version_id: string | null;
  updated_at: string;
}

export interface StudioGraphListResponse {
  items: StudioGraphSummary[];
  total: number;
  limit: number;
  offset: number;
}

export interface StudioGraphVersionSummary {
  id: string;
  version_no: number;
  status: "DRAFT" | "PUBLISHED" | "ARCHIVED";
  ir_sha256: string;
  change_summary: string;
  published_at: string | null;
  updated_at: string;
}

export interface StudioGraphVersionDetail extends StudioGraphVersionSummary {
  spec: GraphSpec;
  ui_layout: Record<string, unknown>;
  diagnostics: GraphDiagnostic[];
}

export interface StudioGraphDetailResponse {
  id: string;
  slug: string;
  name: string;
  description: string;
  kind: "CODE" | "DECLARATIVE";
  active_version_id: string | null;
  versions: StudioGraphVersionSummary[];
  selected_version: StudioGraphVersionDetail | null;
}

export interface StudioSaveDraftResponse {
  version_id: string;
  version_no: number;
  valid: boolean;
  diagnostics: GraphDiagnostic[];
}

export interface StudioValidateResponse {
  valid: boolean;
  ir_sha256: string;
  diagnostics: GraphDiagnostic[];
}

export interface StudioPublishResponse {
  graph_id: string;
  version_id: string;
  version_no: number;
  ir_sha256: string;
  status: string;
  diagnostics: GraphDiagnostic[];
}

export interface StudioTestRunResponse {
  thread_id: string;
  branch_id: string;
  run_id: string;
  graph_version_id: string;
  status: string;
}

export interface StudioRunSummary {
  id: string;
  thread_id: string;
  branch_id: string;
  graph_version_id: string;
  trigger_type: string | null;
  status: string | null;
  execution_epoch: number;
  owner_id: string | null;
  head_checkpoint_id: string | null;
  error_code: string | null;
  usage: Record<string, unknown>;
  created_at: string;
  finished_at: string | null;
}

export interface StudioCheckpointItem {
  checkpoint_id: string;
  parent_checkpoint_id: string | null;
  checkpoint_ns: string;
  run_id: string;
  superstep: number;
  status: string | null;
  graph_version_id: string;
  channel_versions: Record<string, number>;
  metadata: Record<string, unknown>;
  created_at: string;
}

export interface StudioStepMetricItem {
  id: string;
  checkpoint_ns: string;
  superstep: number;
  node_id: string;
  duration_ms: number | null;
  ttft_ms: number | null;
  input_tokens: number | null;
  cached_input_tokens: number | null;
  output_tokens: number | null;
  error_code: string | null;
  execution_epoch: number | null;
  created_at: string;
}

export interface StudioTraceSnapshotResponse {
  run_id: string;
  thread_id: string;
  branch_id: string;
  status: string | null;
  graph_version_id: string;
  execution_epoch: number;
  spec: GraphSpec;
  ui_layout: Record<string, unknown>;
  checkpoints: StudioCheckpointItem[];
  step_metrics: StudioStepMetricItem[];
}

export interface StudioChannelDiffEntry {
  channel: string;
  status: "UNCHANGED" | "ADDED" | "REMOVED" | "MODIFIED";
  before_version: number | null;
  after_version: number | null;
  before?: unknown;
  after?: unknown;
}

export interface StudioCheckpointDiffResponse {
  checkpoint_id: string;
  compare_to_checkpoint_id: string | null;
  checkpoint_ns: string;
  thread_id: string;
  superstep: number;
  diffs: StudioChannelDiffEntry[];
}

export interface StudioArtifactResponse {
  id: string;
  thread_id: string;
  content_type: string;
  byte_size: number;
  sha256: string;
  text: string;
}

export interface StudioTraceEvent {
  mode: string;
  event: string;
  checkpoint_ns: string;
  superstep: number;
  node_id: string | null;
  seq: number;
  payload: Record<string, unknown>;
}

export type LiveNodeStatus =
  | "PENDING"
  | "RUNNING"
  | "SUCCEEDED"
  | "INTERRUPTED"
  | "FAILED";
