import { createStore, type StoreApi } from "zustand/vanilla";
import { useStore } from "zustand";
import {
  createDefaultCache,
  uiTracking,
  type AsyncCache,
} from "./cache";
import { createPreferencesSlice, type PreferencesState } from "./preferences";
import { dict } from "./dict";
import { createNavigationSlice, type NavigationState } from "./navigation";
import type {
  Board,
  Epic,
  ID,
  Issue,
  WorkspaceInfo,
  WorkspaceSnapshot,
} from "./types";

// v2: issues gained type, labels, priority, description and links, and the
// workspace itself is cached. A v1 entry would hydrate issues without those
// arrays, so it is ignored rather than read.
const CACHE_KEY = "workspace:v3";
const LEGACY_CACHE_KEYS = ["workspace:v1", "workspace:v2"];
const ACTIVE_BOARD_KEY = "ui:activeBoardId";

/**
 * Fully flat, normalized state. Every entity is addressed by id in a plain map,
 * so a lookup is O(1) and switching the active board is a pointer change rather
 * than a re-fetch or a re-shape of nested arrays. `boardIssueIds` is a
 * denormalized index (board -> ordered issue ids) so a board's column layout is
 * assembled without scanning every issue.
 */
export interface WorkspaceState extends PreferencesState, NavigationState {
  workspace: WorkspaceInfo | null;
  issuesById: Record<ID, Issue>;
  epicsById: Record<ID, Epic>;
  boardsById: Record<ID, Board>;
  boardIssueIds: Record<ID, ID[]>;
  activeBoardId: ID | null;
  hydrated: boolean;

  ingestSnapshot: (snapshot: WorkspaceSnapshot) => void;
  upsertIssue: (issue: Issue) => void;
  moveIssue: (issueId: ID, columnId: ID, order: number) => void;
  /** Drops an item the server has deleted, until the next snapshot no longer carries it. */
  removeIssue: (issueId: ID) => void;
  setActiveBoard: (boardId: ID | null) => void;
  /**
   * Loads the cached workspace. With `workspaceKey`, an entry cached for another
   * workspace is not loaded: the store starts empty instead, and the entry is
   * left for that workspace to find.
   */
  hydrate: (workspaceKey?: string) => Promise<void>;
  reset: () => void;
}

interface NormalizedData {
  workspace: WorkspaceInfo | null;
  issuesById: Record<ID, Issue>;
  epicsById: Record<ID, Epic>;
  boardsById: Record<ID, Board>;
  boardIssueIds: Record<ID, ID[]>;
}

function indexById<T extends { id: ID }>(items: T[]): Record<ID, T> {
  const out = dict<T>();
  for (const item of items) out[item.id] = item;
  return out;
}

function buildBoardIssueIndex(issues: Issue[]): Record<ID, ID[]> {
  const index = dict<ID[]>();
  for (const issue of issues) (index[issue.boardId] ??= []).push(issue.id);
  return index;
}

const empty: NormalizedData = {
  workspace: null,
  issuesById: dict(),
  epicsById: dict(),
  boardsById: dict(),
  boardIssueIds: dict(),
};

export function createWorkspaceStore(
  cache: AsyncCache = createDefaultCache(),
): StoreApi<WorkspaceState> {
  let persistTimer: ReturnType<typeof setTimeout> | undefined;

  const store = createStore<WorkspaceState>((set, get) => {
    const schedulePersist = () => {
      if (persistTimer) clearTimeout(persistTimer);
      persistTimer = setTimeout(() => {
        const { workspace, issuesById, epicsById, boardsById, boardIssueIds } = get();
        void cache.set<NormalizedData>(CACHE_KEY, {
          workspace,
          issuesById,
          epicsById,
          boardsById,
          boardIssueIds,
        });
      }, 250);
    };

    return {
      ...empty,
      // Read synchronously at construction, not in `hydrate()`: the theme has to
      // be right on the first render, and `hydrate()` is async.
      ...createPreferencesSlice(set),
      ...createNavigationSlice(set, get),
      activeBoardId: null,
      hydrated: false,

      ingestSnapshot: (snapshot) => {
        const epicsById = indexById(snapshot.epics);
        set({
          workspace: snapshot.workspace ?? null,
          issuesById: indexById(snapshot.issues),
          epicsById,
          boardsById: indexById(snapshot.boards),
          boardIssueIds: buildBoardIssueIndex(snapshot.issues),
        });
        // Only epics expand today; an id that names no epic expands nothing.
        get().retainTreeRows((id) => Object.hasOwn(epicsById, id));
        schedulePersist();
      },

      upsertIssue: (issue) => {
        const state = get();
        const existing = state.issuesById[issue.id];
        const issuesById = dict(state.issuesById);
        issuesById[issue.id] = issue;
        let boardIssueIds = state.boardIssueIds;
        if (!existing || existing.boardId !== issue.boardId) {
          boardIssueIds = dict(boardIssueIds);
          if (existing) {
            boardIssueIds[existing.boardId] = (
              boardIssueIds[existing.boardId] ?? []
            ).filter((id) => id !== issue.id);
          }
          boardIssueIds[issue.boardId] = [
            ...(boardIssueIds[issue.boardId] ?? []),
            issue.id,
          ];
        }
        set({ issuesById, boardIssueIds });
        schedulePersist();
      },

      moveIssue: (issueId, columnId, order) => {
        const existing = get().issuesById[issueId];
        if (!existing) return;
        set((state) => {
          const issuesById = dict(state.issuesById);
          issuesById[issueId] = { ...existing, columnId, order };
          return { issuesById };
        });
        schedulePersist();
      },

      removeIssue: (issueId) => {
        const existing = get().issuesById[issueId];
        if (!existing) return;
        set((state) => {
          const issuesById = dict(state.issuesById);
          delete issuesById[issueId];
          const boardIssueIds = dict(state.boardIssueIds);
          boardIssueIds[existing.boardId] = (boardIssueIds[existing.boardId] ?? []).filter((id) => id !== issueId);
          return { issuesById, boardIssueIds };
        });
        schedulePersist();
      },

      setActiveBoard: (boardId) => {
        set({ activeBoardId: boardId });
        uiTracking.write(ACTIVE_BOARD_KEY, boardId);
      },

      hydrate: async (workspaceKey) => {
        const stored = await cache.get<NormalizedData>(CACHE_KEY);
        // One entry holds the workspace shown last; painted under another
        // workspace's name, its boards would pass for that workspace's own.
        const cached =
          stored && (workspaceKey === undefined || stored.workspace?.key === workspaceKey)
            ? stored
            : undefined;
        for (const legacy of LEGACY_CACHE_KEYS) void cache.delete(legacy);
        const activeBoardId = uiTracking.read<ID | null>(
          ACTIVE_BOARD_KEY,
          null,
        );
        set({
          // Structured clone brings the maps back with a prototype again.
          ...(cached
            ? {
                workspace: cached.workspace,
                issuesById: dict(cached.issuesById),
                epicsById: dict(cached.epicsById),
                boardsById: dict(cached.boardsById),
                boardIssueIds: dict(cached.boardIssueIds),
              }
            : empty),
          activeBoardId,
          hydrated: true,
        });
      },

      reset: () => {
        if (persistTimer) clearTimeout(persistTimer);
        // A partial set, so `theme` and `locale` survive: clearing the workspace
        // data is not a reason to throw away how the user wants it displayed.
        set({ ...empty, activeBoardId: null, hydrated: false });
        void cache.delete(CACHE_KEY);
      },
    };
  });

  return store;
}

export const workspaceStore = createWorkspaceStore();

export function useWorkspaceStore<T>(selector: (state: WorkspaceState) => T): T {
  return useStore(workspaceStore, selector);
}
