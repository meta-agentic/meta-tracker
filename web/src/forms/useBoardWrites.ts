import { useCallback, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { ApiError, type WireItem } from "../api";
import { orderBetween, orderForRank } from "../lib/boardDrop";
import { rankBetween } from "../lib/rank";
import { workspaceStore } from "../store/workspaceStore";
import type { ID, Issue } from "../store/types";
import { enterForm, promptFor, type FormDefinition } from "./definition";
import type { ItemWrites } from "./itemWritesContext";
import { check, defaultType, type Effective, type FieldViolation, type Fields } from "./rules";
import { refusal } from "./writes";

/** A drop that waits on the fields its target state needs: what the move prompt asks for. */
export interface PendingMove {
  issue: Issue;
  item: WireItem;
  /** The version the move is made against: the one the board showed. */
  version: number;
  to: ID;
  rank: string | undefined;
  order: number;
  definition: FormDefinition;
}

/** A prompted move the server refused, as the prompt shows it. */
export interface PromptRefusal {
  violations: FieldViolation[];
  message: string | null;
}

/** What a rename or a delete says when it is refused; `title` is the title someone else saved. */
export type WriteOutcome = { ok: true } | { ok: false; message: string; title?: string };

export interface BoardWrites {
  /** Moves `issue` into `to`, between the cards it was dropped between. */
  move: (issue: Issue, to: ID, before: Issue | null, after: Issue | null) => Promise<void>;
  /**
   * Sends the move a prompt held back, with the fields it asked for. Answers
   * what the prompt shows when refused: the violations on its fields, or a
   * sentence; null when the move was made or the prompt has closed.
   */
  movePrompted: (pending: PendingMove, fields: Fields) => Promise<PromptRefusal | null>;
  rename: (issue: Issue, title: string) => Promise<WriteOutcome>;
  remove: (issue: Issue) => Promise<WriteOutcome>;
  /** A refused drop, said on the board until the next one. */
  error: string | null;
  /** A drop the server took, but not quite as dropped, said on the board until the next one. */
  notice: string | null;
  pending: PendingMove | null;
  /** Closes the prompt; the card stays where it was. */
  cancelPending: () => void;
}

function is412(error: unknown): boolean {
  return error instanceof ApiError && error.status === 412;
}

/** The item's type as the rules read it: its own, or the workspace's default. */
function typeOf(cfg: Effective, item: WireItem): string {
  return typeof item.fields.type === "string" ? item.fields.type : (defaultType(cfg) ?? "");
}

/** The column's other cards, in the order the board shows them. */
function columnCards(issue: Issue, column: ID): Issue[] {
  return Object.values(workspaceStore.getState().issuesById)
    .filter((other) => other.boardId === issue.boardId && other.columnId === column && other.id !== issue.id)
    .sort((a, b) => a.order - b.order);
}

/**
 * The server's answer for an item, put on its card until the next snapshot. A
 * card the answer moves is put where its rank sorts in its column, so it sits
 * right even when a snapshot replaced the board's own placement meanwhile.
 */
function settle(issue: Issue, written: WireItem) {
  const store = workspaceStore.getState();
  const current = store.issuesById[issue.id] ?? issue;
  const moved = written.column !== current.columnId || written.rank !== current.rank;
  const order = moved ? (orderForRank(columnCards(current, written.column), written.rank, current.key) ?? current.order) : current.order;
  store.upsertIssue({
    ...current,
    title: written.title,
    columnId: written.column,
    rank: written.rank,
    version: written.version,
    order,
  });
}

/** A rank between the two cards, when both carry one the helper can work with. */
function rankFor(before: Issue | null, after: Issue | null): string | undefined {
  if ((before && before.rank === undefined) || (after && after.rank === undefined)) return undefined;
  return rankBetween(before?.rank ?? null, after?.rank ?? null) ?? undefined;
}

/**
 * Where the card goes in `to` until the server answers. With a rank, between
 * the cards it was dropped between. Without one the server keeps the card's own
 * rank, so it goes where that rank sorts, which the board says.
 */
function placement(issue: Issue, to: ID, before: Issue | null, after: Issue | null, rank: string | undefined): number {
  if (rank !== undefined || issue.rank === undefined) return orderBetween(before, after);
  return orderForRank(columnCards(issue, to), issue.rank, issue.key) ?? orderBetween(before, after);
}

/** A card placed by a drag, and the card as it was before. */
interface Placed {
  previous: Issue | undefined;
  placed: Issue | undefined;
}

function place(id: ID, to: ID, order: number): Placed {
  const store = workspaceStore.getState();
  const previous = store.issuesById[id];
  store.moveIssue(id, to, order);
  return { previous, placed: workspaceStore.getState().issuesById[id] };
}

/**
 * Takes a placed card back. When the store no longer holds the placement, a
 * snapshot or an answer replaced it meanwhile: that is newer than what the drag
 * replaced, so it stays.
 */
function takeBack({ previous, placed }: Placed) {
  const store = workspaceStore.getState();
  if (previous && placed && store.issuesById[placed.id] === placed) store.upsertIssue(previous);
}

/**
 * The board's writes, through the item write API: a drag, a rename and a delete, each
 * made against the version the board showed, so a change someone else made in
 * between is refused with a 412 rather than overwritten.
 *
 * A drag places the card at once and takes it back if the server refuses, or
 * if the state it was dropped on needs fields the item lacks: then the move
 * prompt opens, and only the move the prompt sends places it. The moves of one
 * card are made one after another, each against the version the one before it
 * left, so a second drag never reads the first as someone else's change.
 */
export function useBoardWrites(writes: ItemWrites, cfg: Effective, columnName: (id: ID) => string): BoardWrites {
  const { t, i18n } = useTranslation();
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [pending, setPending] = useState<PendingMove | null>(null);
  // The last move queued for each card: the next one waits for it.
  const queues = useRef(new Map<ID, Promise<void>>());

  // A card with no move in flight starts at once, so a drop is placed in the same render that ends the drag.
  const serial = useCallback(<T,>(id: ID, task: () => Promise<T>): Promise<T> => {
    const queued = queues.current.get(id);
    const run = queued ? queued.then(task) : task();
    const done = run.then(
      () => undefined,
      () => undefined,
    );
    queues.current.set(id, done);
    void done.then(() => {
      if (queues.current.get(id) === done) queues.current.delete(id);
    });
    return run;
  }, []);

  /** One sentence for a refusal: the rule broken, in the reader's language when the client knows it. */
  const sentence = useCallback(
    (refused: unknown, key: string, state: string): string => {
      if (is412(refused)) return t("board.stale", { key });
      const { violations, message } = refusal(refused, t);
      if (message !== null) return message;
      return violations.map((v) => say(v, state)).join(" ");

      function say(v: FieldViolation, stateName: string): string {
        const field = v.field.startsWith("fields.") ? v.field.slice(7) : null;
        const label = field ? (cfg.fields?.[field]?.name ?? field) : t(`form.core.${v.field}`);
        const code = `form.violation.${v.code}`;
        return v.code && i18n.exists(code) ? t(code, { label, state: stateName }) : v.message;
      }
    },
    [cfg, i18n, t],
  );

  const write = useCallback(
    async (issue: Issue, version: number, to: ID, rank: string | undefined, fields?: Fields) => {
      const written = await writes.client.moveItem(issue.key, version, {
        column: to,
        ...(rank ? { rank } : {}),
        ...(fields ? { fields } : {}),
      });
      settle(issue, written);
      writes.refresh();
      // No rank fitted between the cards it was dropped between: it keeps its own.
      if (rank === undefined) setNotice(t("board.rankKept", { key: issue.key, column: columnName(to) }));
    },
    [columnName, t, writes],
  );

  const move = useCallback(
    (dropped: Issue, to: ID, before: Issue | null, after: Issue | null) =>
      serial(dropped.id, async () => {
        setError(null);
        setNotice(null);
        // The card as the moves before this one left it.
        const issue = workspaceStore.getState().issuesById[dropped.id] ?? dropped;
        const rank = rankFor(before, after);
        // Without a rank the server keeps the card's own: within its column that changes nothing, so nothing is sent.
        if (rank === undefined && issue.columnId === to) return;
        const order = placement(issue, to, before, after, rank);
        const placed = place(issue.id, to, order);
        let item: WireItem | null = null;
        try {
          item = await writes.client.getItem(issue.key);
          const version = issue.version ?? item.version;
          const needed = enterForm(cfg, typeOf(cfg, item), item.fields as Fields, to);
          if (needed) {
            takeBack(placed);
            setPending({ issue, item, version, to, rank, order, definition: needed });
            return;
          }
          await write(issue, version, to, rank);
        } catch (refused) {
          takeBack(placed);
          if (is412(refused)) writes.refresh();
          const entering = refusal(refused, t).violations.filter((v) => v.code === "requiredToEnter");
          if (item && entering.length > 0) {
            const version = issue.version ?? item.version;
            setPending({ issue, item, version, to, rank, order, definition: promptFor(cfg, entering.map((v) => v.field)) });
            return;
          }
          setError(sentence(refused, issue.key, columnName(to)));
        }
      }),
    [cfg, columnName, sentence, serial, t, write, writes],
  );

  const movePrompted = useCallback(
    (move: PendingMove, fields: Fields): Promise<PromptRefusal | null> =>
      serial(move.issue.id, async () => {
        const placed = place(move.issue.id, move.to, move.order);
        try {
          await write(move.issue, move.version, move.to, move.rank, fields);
          setPending(null);
          return null;
        } catch (refused) {
          takeBack(placed);
          if (is412(refused)) {
            writes.refresh();
            // Their change may have given the item what the prompt asks for: the board says so, and the prompt closes.
            setPending(null);
            setError(sentence(refused, move.issue.key, columnName(move.to)));
            return null;
          }
          return refusal(refused, t);
        }
      }),
    [columnName, sentence, serial, t, write, writes],
  );

  const rename = useCallback(
    async (issue: Issue, title: string): Promise<WriteOutcome> => {
      const local = check(cfg, { op: "edit", item: { state: issue.columnId, fields: {} }, title });
      if (local.length > 0) {
        const v = local[0];
        return { ok: false, message: t(`form.violation.${v.code}`, { label: t("form.core.title") }) };
      }
      if (title === issue.title) return { ok: true };
      try {
        const version = issue.version ?? (await writes.client.getItem(issue.key)).version;
        settle(issue, await writes.client.editItem(issue.key, version, { title }));
        writes.refresh();
        return { ok: true };
      } catch (refused) {
        if (is412(refused)) {
          writes.refresh();
          const theirs = await writes.client.getItem(issue.key).catch(() => null);
          if (theirs) settle(issue, theirs);
          return { ok: false, message: t("form.stale"), ...(theirs ? { title: theirs.title } : {}) };
        }
        return { ok: false, message: sentence(refused, issue.key, columnName(issue.columnId)) };
      }
    },
    [cfg, columnName, sentence, t, writes],
  );

  const remove = useCallback(
    async (issue: Issue): Promise<WriteOutcome> => {
      try {
        const version = issue.version ?? (await writes.client.getItem(issue.key)).version;
        await writes.client.deleteItem(issue.key, version);
        workspaceStore.getState().removeIssue(issue.id);
        writes.refresh();
        return { ok: true };
      } catch (refused) {
        if (is412(refused)) {
          writes.refresh();
          const theirs = await writes.client.getItem(issue.key).catch(() => null);
          if (theirs) settle(issue, theirs);
          return { ok: false, message: t("board.deleteStale") };
        }
        return { ok: false, message: sentence(refused, issue.key, columnName(issue.columnId)) };
      }
    },
    [columnName, sentence, t, writes],
  );

  const cancelPending = useCallback(() => setPending(null), []);

  return { move, movePrompted, rename, remove, error, notice, pending, cancelPending };
}
