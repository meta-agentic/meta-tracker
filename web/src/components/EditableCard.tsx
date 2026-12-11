import { forwardRef, useEffect, useId, useRef, useState, type ButtonHTMLAttributes, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { useSortable } from "@dnd-kit/sortable";
import type { WriteOutcome } from "../forms/useBoardWrites";
import type { Epic, ID, Issue } from "../store/types";
import { GripIcon, PencilIcon, TrashIcon } from "./icons";
import { IssueCard } from "./IssueCard";
import { Tooltip } from "./Tooltip";
import { useTooltip } from "./useTooltip";

/** An icon-only control on a card: its name for assistive technology, and the app's tooltip on hover and focus. */
const CardAction = forwardRef<HTMLButtonElement, ButtonHTMLAttributes<HTMLButtonElement> & { label: string; icon: ReactNode }>(
  function CardAction({ label, icon, ...button }, ref) {
    const tip = useTooltip();
    return (
      <span className="vec-card__action" {...tip.triggerProps}>
        <button ref={ref} type="button" className="vec-icon-button" aria-label={label} aria-describedby={tip.describedBy} {...button}>
          {icon}
        </button>
        <Tooltip id={tip.id} open={tip.open} text={label} />
      </span>
    );
  },
);

/** The title, edited on the card: Enter or Save writes it, Escape or Cancel leaves it as it was. */
function RenameField({
  issue,
  rename,
  onDone,
}: {
  issue: Issue;
  rename: (issue: Issue, title: string) => Promise<WriteOutcome>;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const [value, setValue] = useState(issue.title);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    inputRef.current?.focus();
    inputRef.current?.select();
  }, []);

  async function save() {
    setBusy(true);
    const outcome = await rename(issue, value);
    setBusy(false);
    if (outcome.ok) return onDone();
    setError(outcome.message);
    if (outcome.title !== undefined) setValue(outcome.title);
    inputRef.current?.focus();
  }

  return (
    <form
      className="vec-card__rename"
      noValidate
      onSubmit={(event) => {
        event.preventDefault();
        void save();
      }}
    >
      <input
        ref={inputRef}
        className="vec-form__input"
        type="text"
        aria-label={t("form.core.title")}
        aria-invalid={error ? true : undefined}
        aria-describedby={error ? `${id}-error` : undefined}
        value={value}
        readOnly={busy}
        onChange={(event) => setValue(event.target.value)}
        onKeyDown={(event) => {
          if (event.key !== "Escape") return;
          event.preventDefault();
          onDone();
        }}
      />
      {error && (
        <p id={`${id}-error`} className="vec-form__error" role="alert">
          {error}
        </p>
      )}
      <span className="vec-card__rename-actions">
        <button type="submit" className="vec-button vec-button--primary" disabled={busy}>
          {t("form.save")}
        </button>
        <button type="button" className="vec-button" onClick={onDone}>
          {t("form.cancel")}
        </button>
      </span>
    </form>
  );
}

export interface EditableCardProps {
  issue: Issue;
  epic: Epic | null;
  onOpen: (issueId: ID) => void;
  rename: (issue: Issue, title: string) => Promise<WriteOutcome>;
  onDelete: (issue: Issue) => void;
}

/**
 * A card on a board a client may write to. The card itself still opens the
 * item; beside it are three controls: the handle it is dragged by from the
 * keyboard (a pointer may drag the whole card), Rename, which edits the title
 * on the card, and Delete.
 */
export function EditableCard({ issue, epic, onOpen, rename, onDelete }: EditableCardProps) {
  const { t } = useTranslation();
  const [renaming, setRenaming] = useState(false);
  const renameRef = useRef<HTMLButtonElement>(null);
  const refocus = useRef(false);
  const { attributes, listeners, setNodeRef, setActivatorNodeRef, transform, transition, isDragging } = useSortable({
    id: issue.id,
    data: { kind: "card" },
    disabled: renaming,
    attributes: { roleDescription: t("board.drag.roleDescription") },
  });

  // Back to Rename once the field has gone, so the keyboard stays where it was.
  useEffect(() => {
    if (renaming || !refocus.current) return;
    refocus.current = false;
    renameRef.current?.focus();
  }, [renaming]);

  return (
    <div
      ref={setNodeRef}
      className="vec-card-shell"
      data-dragging={isDragging || undefined}
      style={{ transform: transform ? `translate3d(${transform.x}px, ${transform.y}px, 0)` : undefined, transition }}
      {...(renaming ? {} : listeners)}
    >
      <IssueCard
        issue={issue}
        epic={epic}
        onOpen={onOpen}
        titleEditor={
          renaming ? (
            <RenameField
              issue={issue}
              rename={rename}
              onDone={() => {
                refocus.current = true;
                setRenaming(false);
              }}
            />
          ) : undefined
        }
      />
      {!renaming && (
        <div className="vec-card__actions">
          <CardAction
            ref={setActivatorNodeRef}
            label={t("board.drag.handle", { key: issue.key })}
            icon={<GripIcon />}
            {...attributes}
            className="vec-icon-button vec-card__handle"
          />
          <CardAction
            ref={renameRef}
            label={t("board.rename", { key: issue.key })}
            icon={<PencilIcon />}
            onClick={() => setRenaming(true)}
          />
          <CardAction label={t("board.delete", { key: issue.key })} icon={<TrashIcon />} onClick={() => onDelete(issue)} />
        </div>
      )}
    </div>
  );
}
