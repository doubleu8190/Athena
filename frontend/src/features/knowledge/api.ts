import {
  apiDelete,
  apiDownload,
  apiGet,
  apiMultipart,
  apiPatch,
  apiPost,
  apiPut,
  type DownloadedFile,
} from "../../shared/api/client";
import type {
  KnowledgeBase,
  KnowledgeBaseInput,
  KnowledgeBaseListResponse,
  KnowledgeBasePatch,
  KnowledgeDocument,
  KnowledgeDocumentListQuery,
  KnowledgeDocumentListResponse,
  KnowledgeImportResponse,
  KnowledgeListQuery,
  KnowledgeSearchHit,
  KnowledgeSearchResponse,
  KnowledgeVersion,
  KnowledgeVersionChunkListResponse,
} from "./model";

function basePath(baseId: string): string {
  return `/knowledge-bases/${encodeURIComponent(baseId)}`;
}

function documentPath(baseId: string, documentId: string): string {
  return `${basePath(baseId)}/documents/${encodeURIComponent(documentId)}`;
}

function idempotencyHeaders(key: string): HeadersInit {
  return { "Idempotency-Key": key };
}

const DIRECTORY_PAGE_SIZE = 100;
export const MAX_KNOWLEDGE_DIRECTORY_PAGES = 10;

export function listKnowledgeBases(
  query: KnowledgeListQuery = {},
): Promise<KnowledgeBaseListResponse> {
  const queryParams: {
    page?: number;
    page_size?: number;
    visibility_scope?: "company" | "department" | "personal" | "restricted";
    owner_department_id?: string;
    include_manageable?: boolean;
    q?: string;
  } = {};
  if (query.page !== undefined) {
    queryParams.page = query.page;
  }
  if (query.pageSize !== undefined) {
    queryParams.page_size = query.pageSize;
  }
  if (query.visibilityScope !== undefined) {
    queryParams.visibility_scope = query.visibilityScope;
  }
  if (query.ownerDepartmentId !== undefined && query.ownerDepartmentId.trim()) {
    queryParams.owner_department_id = query.ownerDepartmentId.trim();
  }
  if (query.includeManageable !== undefined) {
    queryParams.include_manageable = query.includeManageable;
  }
  if (query.q !== undefined && query.q.trim()) {
    queryParams.q = query.q.trim();
  }
  return apiGet("/api/v1/knowledge-bases", {
    params: { query: queryParams },
  });
}

export async function listAllKnowledgeBases(): Promise<KnowledgeBase[]> {
  const bases: KnowledgeBase[] = [];
  for (let page = 1; page <= MAX_KNOWLEDGE_DIRECTORY_PAGES; page += 1) {
    const result = await listKnowledgeBases({
      page,
      pageSize: DIRECTORY_PAGE_SIZE,
    });
    bases.push(...result.items);
    const total = (result as KnowledgeBaseListResponse & { total?: unknown }).total;
    if (
      result.items.length < DIRECTORY_PAGE_SIZE ||
      (typeof total === "number" && bases.length >= total)
    ) {
      break;
    }
  }
  return bases;
}

export function getKnowledgeBase(baseId: string): Promise<KnowledgeBase> {
  return apiGet("/api/v1/knowledge-bases/{base_id}", {
    params: { path: { base_id: baseId } },
  });
}

export function createKnowledgeBase(
  input: KnowledgeBaseInput,
): Promise<KnowledgeBase> {
  return apiPost("/api/v1/knowledge-bases", {
    body: input,
  });
}

export function updateKnowledgeBase(
  baseId: string,
  input: KnowledgeBasePatch,
): Promise<KnowledgeBase> {
  return apiPatch("/api/v1/knowledge-bases/{base_id}", {
    body: input,
    params: { path: { base_id: baseId } },
  });
}

export function deleteKnowledgeBase(baseId: string): Promise<void> {
  return apiDelete("/api/v1/knowledge-bases/{base_id}", {
    params: { path: { base_id: baseId } },
  });
}

export function listKnowledgeDocuments(
  baseId: string,
  query: KnowledgeDocumentListQuery = {},
): Promise<KnowledgeDocumentListResponse> {
  const queryParams: {
    page?: number;
    page_size?: number;
    q?: string;
    status?: string;
  } = {};
  if (query.page !== undefined) {
    queryParams.page = query.page;
  }
  if (query.pageSize !== undefined) {
    queryParams.page_size = query.pageSize;
  }
  if (query.q !== undefined && query.q.trim()) {
    queryParams.q = query.q.trim();
  }
  if (query.status !== undefined) {
    queryParams.status = query.status;
  }
  return apiGet("/api/v1/knowledge-bases/{base_id}/documents", {
    params: {
      path: { base_id: baseId },
      query: queryParams,
    },
  });
}

export function listKnowledgeVersionChunks(
  baseId: string,
  documentId: string,
  versionId: string,
  query: { page?: number; pageSize?: number } = {},
): Promise<KnowledgeVersionChunkListResponse> {
  const queryParams: { page?: number; page_size?: number } = {};
  if (query.page !== undefined) {
    queryParams.page = query.page;
  }
  if (query.pageSize !== undefined) {
    queryParams.page_size = query.pageSize;
  }
  return apiGet(
    "/api/v1/knowledge-bases/{base_id}/documents/{document_id}/versions/{version_id}/chunks",
    {
      params: {
        path: {
          base_id: baseId,
          document_id: documentId,
          version_id: versionId,
        },
        query: queryParams,
      },
    },
  );
}

export function listKnowledgeVersions(
  baseId: string,
  documentId: string,
): Promise<KnowledgeVersion[]> {
  return apiGet(
    "/api/v1/knowledge-bases/{base_id}/documents/{document_id}/versions",
    {
      params: { path: { base_id: baseId, document_id: documentId } },
    },
  );
}

export function importKnowledgeText(
  baseId: string,
  title: string,
  text: string,
  idempotencyKey: string,
): Promise<KnowledgeImportResponse> {
  return apiPost("/api/v1/knowledge-bases/{base_id}/documents/text", {
    body: { title, text },
    params: {
      header: { "Idempotency-Key": idempotencyKey },
      path: { base_id: baseId },
    },
  });
}

export function uploadKnowledgeDocument(
  baseId: string,
  title: string,
  file: File,
  idempotencyKey: string,
): Promise<KnowledgeImportResponse> {
  const form = new FormData();
  form.set("title", title);
  form.set("file", file);
  return apiMultipart<KnowledgeImportResponse>(
    `${basePath(baseId)}/documents/upload`,
    form,
    { method: "POST", headers: idempotencyHeaders(idempotencyKey) },
  );
}

export function replaceKnowledgeText(
  baseId: string,
  documentId: string,
  title: string,
  text: string,
  idempotencyKey: string,
): Promise<KnowledgeImportResponse> {
  return apiPost(
    "/api/v1/knowledge-bases/{base_id}/documents/{document_id}/versions/text",
    {
      body: { title, text },
      params: {
        header: { "Idempotency-Key": idempotencyKey },
        path: { base_id: baseId, document_id: documentId },
      },
    },
  );
}

export function replaceKnowledgeFile(
  baseId: string,
  documentId: string,
  file: File,
  idempotencyKey: string,
): Promise<KnowledgeImportResponse> {
  const form = new FormData();
  form.set("file", file);
  return apiMultipart<KnowledgeImportResponse>(
    `${documentPath(baseId, documentId)}/versions/upload`,
    form,
    { method: "POST", headers: idempotencyHeaders(idempotencyKey) },
  );
}

export function renameKnowledgeDocument(
  baseId: string,
  documentId: string,
  title: string,
): Promise<KnowledgeDocument> {
  return apiPatch("/api/v1/knowledge-bases/{base_id}/documents/{document_id}", {
    body: { title },
    params: { path: { base_id: baseId, document_id: documentId } },
  });
}

export function deleteKnowledgeDocument(
  baseId: string,
  documentId: string,
): Promise<void> {
  return apiDelete(
    "/api/v1/knowledge-bases/{base_id}/documents/{document_id}",
    {
      params: { path: { base_id: baseId, document_id: documentId } },
    },
  );
}

export function retryKnowledgeVersion(
  baseId: string,
  documentId: string,
  versionId: string,
): Promise<KnowledgeVersion> {
  return apiPost(
    "/api/v1/knowledge-bases/{base_id}/documents/{document_id}/versions/{version_id}/retry",
    {
      params: {
        path: {
          base_id: baseId,
          document_id: documentId,
          version_id: versionId,
        },
      },
    },
  );
}

export function downloadKnowledgeSource(
  baseId: string,
  documentId: string,
  versionId: string,
): Promise<DownloadedFile> {
  return apiDownload(
    `${documentPath(baseId, documentId)}/versions/${encodeURIComponent(
      versionId,
    )}/source`,
    { method: "GET" },
  );
}

export function searchKnowledgeBase(
  baseId: string,
  query: string,
  limit: number,
): Promise<KnowledgeSearchResponse> {
  return apiPost("/api/v1/knowledge-bases/{base_id}/search", {
    body: { query, limit },
    params: { path: { base_id: baseId } },
  });
}

export function getKnowledgeChunk(
  baseId: string,
  chunkId: string,
): Promise<KnowledgeSearchHit> {
  return apiGet("/api/v1/knowledge-bases/{base_id}/chunks/{chunk_id}", {
    params: { path: { base_id: baseId, chunk_id: chunkId } },
  });
}

export function listProjectKnowledgeBases(
  projectId: string,
): Promise<KnowledgeBase[]> {
  return apiGet("/api/v1/projects/{project_id}/knowledge-bases", {
    params: { path: { project_id: projectId } },
  });
}

export function bindProjectKnowledgeBase(
  projectId: string,
  baseId: string,
): Promise<void> {
  return apiPut("/api/v1/projects/{project_id}/knowledge-bases/{base_id}", {
    params: { path: { base_id: baseId, project_id: projectId } },
  });
}

export function unbindProjectKnowledgeBase(
  projectId: string,
  baseId: string,
): Promise<void> {
  return apiDelete("/api/v1/projects/{project_id}/knowledge-bases/{base_id}", {
    params: { path: { base_id: baseId, project_id: projectId } },
  });
}
