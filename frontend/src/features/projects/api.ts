import {
  apiDelete,
  apiGet,
  apiPatch,
  apiPost,
} from "../../shared/api/client";
import type {
  Project,
  ProjectCreateInput,
  ProjectListQuery,
  ProjectListResponse,
  ProjectUpdateInput,
} from "./model";

export interface DeleteProjectOptions {
  /** 为 true 时在同事务内将项目内闲置会话解绑为无项目会话后再软删项目。 */
  detachSessions?: boolean;
}

const DIRECTORY_PAGE_SIZE = 100;
export const MAX_PROJECT_DIRECTORY_PAGES = 10;

export function listProjects(
  query: ProjectListQuery = {},
): Promise<ProjectListResponse> {
  const queryParams: { page?: number; page_size?: number } = {};
  if (query.page !== undefined) {
    queryParams.page = query.page;
  }
  if (query.pageSize !== undefined) {
    queryParams.page_size = query.pageSize;
  }
  return apiGet("/api/v1/projects", {
    params: { query: queryParams },
  });
}

export async function listAllProjects(): Promise<Project[]> {
  const projects: Project[] = [];
  for (let page = 1; page <= MAX_PROJECT_DIRECTORY_PAGES; page += 1) {
    const result = await listProjects({
      page,
      pageSize: DIRECTORY_PAGE_SIZE,
    });
    projects.push(...result.items);
    if (result.items.length < DIRECTORY_PAGE_SIZE || projects.length >= result.total) {
      break;
    }
  }

  return projects;
}

export function getProject(projectId: string): Promise<Project> {
  return apiGet("/api/v1/projects/{project_id}", {
    params: { path: { project_id: projectId } },
  });
}

export function createProject(input: ProjectCreateInput): Promise<Project> {
  return apiPost("/api/v1/projects", {
    body: input,
  });
}

export function updateProject(
  projectId: string,
  input: ProjectUpdateInput,
): Promise<Project> {
  return apiPatch("/api/v1/projects/{project_id}", {
    body: input,
    params: { path: { project_id: projectId } },
  });
}

export function deleteProject(
  projectId: string,
  options?: DeleteProjectOptions,
): Promise<void> {
  return apiDelete("/api/v1/projects/{project_id}", {
    params: {
      path: { project_id: projectId },
      query: options?.detachSessions ? { detach_sessions: true } : undefined,
    },
  });
}
