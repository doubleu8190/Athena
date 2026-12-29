import {
  createContext,
  useCallback,
  useContext,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type PropsWithChildren,
} from "react";
import { useLocation, useNavigationType } from "react-router-dom";

import {
  isProjectNotFound,
  projectErrorMessage,
} from "../projects/errorMessages";
import { useProject } from "../projects/hooks";
import type { PendingSessionUpload } from "../files/model";

interface DraftChatState {
  contextNotice: string | null;
  contextReady: boolean;
  draft: string;
  /** 知识库三态范围：null 企业默认 / [] 关闭检索 / string[] 显式指定。 */
  knowledgeBaseIds: string[] | null;
  /** 场景化模型配置 ID：null 表示使用系统默认模型。 */
  modelProfileId: string | null;
  pendingUploads: PendingSessionUpload[];
  projectId: string | null;
  selectedSkillIds: string[];
  selectedWorkflowVersionId: string | null;
}

interface DraftChatEntry extends DraftChatState {
  projectContext: "manual" | "pending" | "ready";
}

interface DraftChatStore {
  activeKey: string | null;
  entries: Record<string, DraftChatEntry>;
}

export const MAX_DRAFT_ENTRIES = 32;

export interface SessionSubmissionHandoff {
  draft: string;
  error: string | null;
  inputFileIds?: string[];
  knowledgeBaseIds?: string[] | null;
  modelProfileId?: string | null;
  pendingUploads?: PendingSessionUpload[];
  requestId: string;
  reuseRequestId: boolean;
  selectedSkillIds?: string[];
}

interface DraftProjectContextValue {
  chooseProject: (projectId: string | null) => void;
  contextNotice: string | null;
  contextReady: boolean;
  projectId: string | null;
}

interface DraftInputContextValue {
  draft: string;
  knowledgeBaseIds: string[] | null;
  modelProfileId: string | null;
  pendingUploads: PendingSessionUpload[];
  selectedSkillIds: string[];
  selectedWorkflowVersionId: string | null;
  setDraft: (draft: string) => void;
  setKnowledgeBaseIds: (knowledgeBaseIds: string[] | null) => void;
  setModelProfileId: (modelProfileId: string | null) => void;
  setPendingUploads: (uploads: PendingSessionUpload[]) => void;
  setSelectedSkillIds: (skillIds: string[]) => void;
  setSelectedWorkflowVersionId: (workflowVersionId: string | null) => void;
}

interface DraftHandoffContextValue {
  clearSessionHandoff: (sessionId: string) => void;
  getSessionHandoff: (
    sessionId: string,
  ) => SessionSubmissionHandoff | null;
  setSessionHandoff: (
    sessionId: string,
    handoff: SessionSubmissionHandoff,
  ) => void;
}

type DraftChatContextValue = DraftProjectContextValue &
  DraftInputContextValue &
  DraftHandoffContextValue;

const DraftProjectContext = createContext<DraftProjectContextValue | null>(
  null,
);
const DraftInputContext = createContext<DraftInputContextValue | null>(null);
const DraftHandoffContext = createContext<DraftHandoffContextValue | null>(
  null,
);

function requestedProjectIdFromLocation(
  pathname: string,
  search: string,
): string | null {
  if (pathname !== "/chat/new") {
    return null;
  }
  return new URLSearchParams(search).get("project");
}

function isDraftRoute(pathname: string): boolean {
  return pathname === "/chat" || pathname === "/chat/new";
}

function createEntry(requestedProjectId: string | null): DraftChatEntry {
  return {
    contextNotice: null,
    contextReady: !requestedProjectId,
    draft: "",
    knowledgeBaseIds: null,
    modelProfileId: null,
    pendingUploads: [],
    projectContext: requestedProjectId ? "pending" : "ready",
    projectId: null,
    selectedSkillIds: [],
    selectedWorkflowVersionId: null,
  };
}

function trimDraftEntries(
  entries: Record<string, DraftChatEntry>,
  activeKey: string,
): Record<string, DraftChatEntry> {
  const keys = Object.keys(entries);
  if (keys.length <= MAX_DRAFT_ENTRIES) {
    return entries;
  }
  const retained = new Set<string>();
  retained.add(activeKey);
  for (
    let index = keys.length - 1;
    index >= 0 && retained.size < MAX_DRAFT_ENTRIES;
    index -= 1
  ) {
    retained.add(keys[index]);
  }
  const trimmed: Record<string, DraftChatEntry> = {};
  for (const key of keys) {
    if (retained.has(key)) {
      trimmed[key] = entries[key];
    }
  }
  return trimmed;
}

export function DraftChatProvider({ children }: PropsWithChildren) {
  const location = useLocation();
  const navigationType = useNavigationType();
  const requestedProjectId = requestedProjectIdFromLocation(
    location.pathname,
    location.search,
  );
  const requestedProject = useProject(requestedProjectId);
  const [store, setStore] = useState<DraftChatStore>(() => {
    if (!isDraftRoute(location.pathname)) {
      return { activeKey: null, entries: {} };
    }
    return {
      activeKey: location.key,
      entries: { [location.key]: createEntry(requestedProjectId) },
    };
  });
  const sessionHandoffsRef = useRef<Record<string, SessionSubmissionHandoff>>(
    {},
  );

  useLayoutEffect(() => {
    if (!isDraftRoute(location.pathname)) {
      return;
    }

    setStore((current) => {
      if (current.activeKey === location.key) {
        return current;
      }
      // 新历史项按显式新建清空；POP 返回时恢复该历史项原先的草稿快照。
      const savedEntry =
        navigationType === "POP" ? current.entries[location.key] : undefined;
      const entry = savedEntry ?? createEntry(requestedProjectId);
      const entries = { ...current.entries };
      delete entries[location.key];
      entries[location.key] = entry;
      return {
        activeKey: location.key,
        entries: trimDraftEntries(entries, location.key),
      };
    });
  }, [
    location.key,
    location.pathname,
    navigationType,
    requestedProjectId,
  ]);

  useLayoutEffect(() => {
    if (
      !isDraftRoute(location.pathname) ||
      !requestedProjectId
    ) {
      return;
    }

    setStore((current) => {
      const entry = current.entries[location.key];
      if (
        current.activeKey !== location.key ||
        !entry ||
        entry.projectContext !== "pending"
      ) {
        return current;
      }

      let nextEntry: DraftChatEntry;
      if (requestedProject.data) {
        nextEntry = {
          ...entry,
          contextNotice: null,
          contextReady: true,
          projectContext: "ready",
          projectId: requestedProject.data.id,
        };
      } else if (requestedProject.isError) {
        // 跨用户项目与不存在项目使用同一回退文案，不暴露资源是否存在。
        nextEntry = {
          ...entry,
          contextNotice: isProjectNotFound(requestedProject.error)
            ? "该项目不可访问，已切换为未归属项目。"
            : projectErrorMessage(requestedProject.error),
          contextReady: true,
          projectContext: "ready",
          projectId: null,
        };
      } else {
        nextEntry = {
          ...entry,
          contextNotice: null,
          contextReady: false,
          projectId: null,
        };
      }

      return {
        ...current,
        entries: { ...current.entries, [location.key]: nextEntry },
      };
    });
  }, [
    location.key,
    location.pathname,
    requestedProject.data,
    requestedProject.error,
    requestedProject.isError,
    requestedProjectId,
  ]);

  const chooseProject = useCallback((projectId: string | null) => {
    setStore((current) => {
      if (!current.activeKey) {
        return current;
      }
      const entry = current.entries[current.activeKey];
      if (!entry) {
        return current;
      }
      return {
        ...current,
        entries: {
          ...current.entries,
          [current.activeKey]: {
            ...entry,
            contextNotice: null,
            contextReady: true,
            projectContext: "manual",
            projectId,
          },
        },
      };
    });
  }, []);

  const setDraft = useCallback((draft: string) => {
    setStore((current) => {
      if (!current.activeKey) {
        return current;
      }
      const entry = current.entries[current.activeKey];
      if (!entry) {
        return current;
      }
      return {
        ...current,
        entries: {
          ...current.entries,
          [current.activeKey]: {
            ...entry,
            draft,
          },
        },
      };
    });
  }, []);

  const setPendingUploads = useCallback(
    (pendingUploads: PendingSessionUpload[]) => {
      setStore((current) => {
        if (!current.activeKey) {
          return current;
        }
        const entry = current.entries[current.activeKey];
        if (!entry) {
          return current;
        }
        return {
          ...current,
          entries: {
            ...current.entries,
            [current.activeKey]: {
              ...entry,
              pendingUploads,
            },
          },
        };
      });
    },
    [],
  );

  const setSelectedSkillIds = useCallback((selectedSkillIds: string[]) => {
    setStore((current) => {
      if (!current.activeKey) {
        return current;
      }
      const entry = current.entries[current.activeKey];
      if (!entry) {
        return current;
      }
      return {
        ...current,
        entries: {
          ...current.entries,
          [current.activeKey]: {
            ...entry,
            selectedSkillIds,
          },
        },
      };
    });
  }, []);

  const setKnowledgeBaseIds = useCallback(
    (knowledgeBaseIds: string[] | null) => {
      setStore((current) => {
        if (!current.activeKey) {
          return current;
        }
        const entry = current.entries[current.activeKey];
        if (!entry) {
          return current;
        }
        return {
          ...current,
          entries: {
            ...current.entries,
            [current.activeKey]: {
              ...entry,
              knowledgeBaseIds,
            },
          },
        };
      });
    },
    [],
  );

  const setModelProfileId = useCallback((modelProfileId: string | null) => {
    setStore((current) => {
      if (!current.activeKey) {
        return current;
      }
      const entry = current.entries[current.activeKey];
      if (!entry) {
        return current;
      }
      return {
        ...current,
        entries: {
          ...current.entries,
          [current.activeKey]: {
            ...entry,
            modelProfileId,
          },
        },
      };
    });
  }, []);

  const setSelectedWorkflowVersionId = useCallback(
    (selectedWorkflowVersionId: string | null) => {
      setStore((current) => {
        if (!current.activeKey) {
          return current;
        }
        const entry = current.entries[current.activeKey];
        if (!entry) {
          return current;
        }
        return {
          ...current,
          entries: {
            ...current.entries,
            [current.activeKey]: {
              ...entry,
              selectedWorkflowVersionId,
            },
          },
        };
      });
    },
    [],
  );

  const setSessionHandoff = useCallback(
    (sessionId: string, handoff: SessionSubmissionHandoff) => {
      const store = sessionHandoffsRef.current;
      delete store[sessionId];
      store[sessionId] = handoff;
      const keys = Object.keys(store);
      if (keys.length > MAX_DRAFT_ENTRIES) {
        for (let index = 0; index < keys.length - MAX_DRAFT_ENTRIES; index += 1) {
          delete store[keys[index]];
        }
      }
    },
    [],
  );

  const getSessionHandoff = useCallback(
    (sessionId: string) => sessionHandoffsRef.current[sessionId] ?? null,
    [],
  );

  const clearSessionHandoff = useCallback((sessionId: string) => {
    delete sessionHandoffsRef.current[sessionId];
  }, []);

  const activeEntry =
    (store.activeKey ? store.entries[store.activeKey] : null) ??
    createEntry(requestedProjectId);
  const {
    contextNotice,
    contextReady,
    draft,
    knowledgeBaseIds,
    modelProfileId,
    pendingUploads,
    projectId,
    selectedSkillIds,
    selectedWorkflowVersionId,
  } = activeEntry;
  const projectValue = useMemo<DraftProjectContextValue>(
    () => ({
      chooseProject,
      contextNotice,
      contextReady,
      projectId,
    }),
    [chooseProject, contextNotice, contextReady, projectId],
  );
  const inputValue = useMemo<DraftInputContextValue>(
    () => ({
      draft,
      knowledgeBaseIds,
      modelProfileId,
      pendingUploads,
      selectedSkillIds,
      selectedWorkflowVersionId,
      setDraft,
      setKnowledgeBaseIds,
      setModelProfileId,
      setPendingUploads,
      setSelectedSkillIds,
      setSelectedWorkflowVersionId,
    }),
    [
      draft,
      knowledgeBaseIds,
      modelProfileId,
      pendingUploads,
      selectedSkillIds,
      selectedWorkflowVersionId,
      setDraft,
      setKnowledgeBaseIds,
      setModelProfileId,
      setPendingUploads,
      setSelectedSkillIds,
      setSelectedWorkflowVersionId,
    ],
  );
  const handoffValue = useMemo<DraftHandoffContextValue>(
    () => ({
      clearSessionHandoff,
      getSessionHandoff,
      setSessionHandoff,
    }),
    [clearSessionHandoff, getSessionHandoff, setSessionHandoff],
  );

  return (
    <DraftHandoffContext.Provider value={handoffValue}>
      <DraftProjectContext.Provider value={projectValue}>
        <DraftInputContext.Provider value={inputValue}>
          {children}
        </DraftInputContext.Provider>
      </DraftProjectContext.Provider>
    </DraftHandoffContext.Provider>
  );
}

export function useDraftProject(): DraftProjectContextValue {
  const value = useContext(DraftProjectContext);
  if (!value) {
    throw new Error("useDraftProject must be used within DraftChatProvider");
  }
  return value;
}

export function useDraftInput(): DraftInputContextValue {
  const value = useContext(DraftInputContext);
  if (!value) {
    throw new Error("useDraftInput must be used within DraftChatProvider");
  }
  return value;
}

export function useDraftHandoffs(): DraftHandoffContextValue {
  const value = useContext(DraftHandoffContext);
  if (!value) {
    throw new Error("useDraftHandoffs must be used within DraftChatProvider");
  }
  return value;
}

export function useDraftChat(): DraftChatContextValue {
  const project = useDraftProject();
  const input = useDraftInput();
  const handoffs = useDraftHandoffs();
  return { ...project, ...input, ...handoffs };
}
