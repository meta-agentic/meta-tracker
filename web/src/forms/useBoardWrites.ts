import { useCallback, useState } from "react";
import { useTranslation } from "react-i18next";
import { ApiError, type WireItem } from "../api";
import { orderBetween } from "../lib/boardDrop";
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

/** The server's answer for an item, put on its card until the next snapshot. */
function settle(issue: Issue, written: WireItem) {
  const store = workspaceStore.getState();
  const current = store.issuesById[issue.id] ?? issue;
  store.upsertIssue({
    ...current,
    title: written.title,
    columnId: written.column,
    rank: written.rank,
    version: written.version,
  });
}

/** A rank between the two cards, when both carry one the helper can work with. */
function rankFor(before: Issue | null, after: Issue | null): string | undefined {
  if ((before && before.rank === undefined) || (after && after.rank === undefined)) return undefined;
  return rankBetween(before?.rank ?? null, after?.rank ?? null) ?? undefined;
}

/**
 * The board's writes, through the item write API: a drag, a rename and a delete, each
 * made against the version the board showed, so a change someone else made in
 * between is refused with a 412 rather than overwritten.
 *
 * A drag places the card at once and takes it back if the server refuses. A
 * drop on a state that needs fields the item lacks does not place it: it opens
 * the move prompt, and only the move the prompt sends places it.
 */
export function useBoardWrites(writes: ItemWrites, cfg: Effective, columnName: (id: ID) => string): BoardWrites {
  const { t, i18n } = useTranslation();
  const [error, setError] = useState<string | null>(null);
  const [pending, setPending] = useState<PendingMove | null>(null);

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

  const send = useCallback(
    async (issue: Issue, version: number, to: ID, rank: string | undefined, order: number, fields?: Fields) => {
      const store = workspaceStore.getState();
      const previous = store.issuesById[issue.id] ?? issue;
      store.moveIssue(issue.id, to, order);
      try {
        const written = await writes.client.moveItem(issue.key, version, {
          column: to,
          ...(rank ? { rank } : {}),
          ...(fields ? { fields } : {}),
        });
        settle(issue, written);
        writes.refresh();
      } catch (refused) {
        workspaceStore.getState().upsertIssue(previous);
        if (is412(refused)) writes.refresh();
        throw refused;
      }
    },
    [writes],
  );

  const move = useCallback(
    async (issue: Issue, to: ID, before: Issue | null, after: Issue | null) => {
      setError(null);
      const rank = rankFor(before, after);
      const order = orderBetween(before, after);
      let item: WireItem | null = null;
      try {
        item = await writes.client.getItem(issue.key);
        const version = issue.version ?? item.version;
        const needed = enterForm(cfg, typeOf(cfg, item), item.fields as Fields, to);
        if (needed) {
          setPending({ issue, item, version, to, rank, order, definition: needed });
          return;
        }
        await send(issue, version, to, rank, order);
      } catch (refused) {
        const entering = refusal(refused, t).violations.filter((v) => v.code === "requiredToEnter");
        if (item && entering.length > 0) {
          const version = issue.version ?? item.version;
          setPending({ issue, item, version, to, rank, order, definition: promptFor(cfg, entering.map((v) => v.field)) });
          return;
        }
        setError(sentence(refused, issue.key, columnName(to)));
      }
    },
    [cfg, columnName, send, sentence, t, writes],
  );

  const movePrompted = useCallback(
    async (move: PendingMove, fields: Fields): Promise<PromptRefusal | null> => {
      try {
        await send(move.issue, move.version, move.to, move.rank, move.order, fields);
        setPending(null);
        return null;
      } catch (refused) {
        if (is412(refused)) {
          // Their change may have given the item what the prompt asks for: the board says so, and the prompt closes.
          setPending(null);
          setError(sentence(refused, move.issue.key, columnName(move.to)));
          return null;
        }
        return refusal(refused, t);
      }
    },
    [columnName, send, sentence, t],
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

  return { move, movePrompted, rename, remove, error, pending, cancelPending };
}
