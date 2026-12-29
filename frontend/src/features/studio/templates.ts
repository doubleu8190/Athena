import type { GraphSpec, StudioGraphTemplate } from "./types";

export interface TemplateSummary {
  nodeCount: number;
  channelNames: string[];
  patternTags: string[];
  hasHumanTask: boolean;
  hasRouter: boolean;
}

export function summarizeTemplate(
  template: StudioGraphTemplate,
): TemplateSummary {
  const { spec } = template;
  const nodes = spec.nodes ?? [];
  const edges = spec.edges ?? [];
  const channelNames = Object.keys(spec.channels ?? {});

  const staticOutCount = new Map<string, number>();
  for (const edge of edges) {
    if ((edge.kind ?? "STATIC") === "STATIC" && edge.to !== "__END__") {
      staticOutCount.set(edge.from, (staticOutCount.get(edge.from) ?? 0) + 1);
    }
  }
  const hasFanOut = Array.from(staticOutCount.values()).some((c) => c >= 2);
  const hasRouter = nodes.some((n) => n.type === "branch_router_node");
  const hasHumanTask = nodes.some((n) => n.type === "human_task_node");
  const hasLoop = detectCycle(nodes.map((n) => n.id), collectDirectedEdges(spec));

  const patternTags: string[] = [];
  if (hasFanOut) patternTags.push("并行扇出");
  if (hasRouter) patternTags.push("条件路由");
  if (hasLoop) patternTags.push("闭环迭代");
  if (hasHumanTask) patternTags.push("人工审阅");
  if (patternTags.length === 0) patternTags.push("顺序编排");

  return {
    nodeCount: nodes.length,
    channelNames,
    patternTags,
    hasHumanTask,
    hasRouter,
  };
}

function collectDirectedEdges(
  spec: GraphSpec,
): Array<{ from: string; to: string }> {
  const result: Array<{ from: string; to: string }> = [];
  for (const edge of spec.edges ?? []) {
    if (edge.from && edge.to && edge.to !== "__END__") {
      result.push({ from: edge.from, to: edge.to });
    }
  }
  for (const node of spec.nodes ?? []) {
    const config = node.config ?? {};
    if (node.type === "branch_router_node") {
      const cases = Array.isArray(config.cases) ? config.cases : [];
      for (const item of cases) {
        if (item && typeof item === "object") {
          const target = (item as Record<string, unknown>).target;
          if (typeof target === "string" && target && target !== "__END__") {
            result.push({ from: node.id, to: target });
          }
        }
      }
      if (
        typeof config.default_target === "string" &&
        config.default_target &&
        config.default_target !== "__END__"
      ) {
        result.push({ from: node.id, to: config.default_target });
      }
    }
    if (
      node.type === "human_task_node" &&
      typeof config.on_reject_target === "string" &&
      config.on_reject_target &&
      config.on_reject_target !== "__END__"
    ) {
      result.push({ from: node.id, to: config.on_reject_target });
    }
  }
  return result;
}

function detectCycle(
  nodeIds: string[],
  edges: Array<{ from: string; to: string }>,
): boolean {
  const adj = new Map<string, string[]>();
  for (const edge of edges) {
    const list = adj.get(edge.from) ?? [];
    list.push(edge.to);
    adj.set(edge.from, list);
  }
  const color = new Map<string, number>();
  const dfs = (id: string): boolean => {
    color.set(id, 1);
    for (const next of adj.get(id) ?? []) {
      const state = color.get(next) ?? 0;
      if (state === 1) return true;
      if (state === 0 && dfs(next)) return true;
    }
    color.set(id, 2);
    return false;
  };
  for (const id of nodeIds) {
    if ((color.get(id) ?? 0) === 0 && dfs(id)) {
      return true;
    }
  }
  return false;
}

export function suggestTemplateGraphMeta(
  template: StudioGraphTemplate,
  existingSlugs: Iterable<string>,
): { slug: string; name: string; description: string } {
  const taken = new Set(existingSlugs);
  const baseSlug = template.slug.trim() || "workflow";
  let slug = baseSlug;
  let index = 1;
  while (taken.has(slug)) {
    slug = `${baseSlug}_${index}`;
    index += 1;
  }
  const baseName = template.name.replace(/\s*模板$/, "").trim() || template.name;
  const name = index === 1 ? baseName : `${baseName} ${index - 1}`;
  return {
    slug,
    name,
    description: template.description,
  };
}

export function applyTemplateToSpec(
  currentSpec: GraphSpec,
  template: StudioGraphTemplate,
): GraphSpec {
  const cloned = structuredClone(template.spec);
  return {
    ...cloned,
    schema_version: cloned.schema_version || currentSpec.schema_version || 1,
    slug: currentSpec.slug,
    name: currentSpec.name,
    ui_layout: {},
  };
}
