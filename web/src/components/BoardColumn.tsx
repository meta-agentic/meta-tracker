import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { useNumberFormat } from "../i18n/format";
import type { Column, ID, Issue } from "../store/types";

/** Cards rendered per column before the rest collapse into a "+N more" line. */
export const COLUMN_CARD_LIMIT = 50;

/**
 * One column of the board: its name, its count, and the first
 * {@link COLUMN_CARD_LIMIT} of its cards, drawn by `children`. A board that
 * takes drops passes `columnRef`, the node a card is dropped on, and
 * `dropping` while a card is over it.
 */
export function BoardColumn({
  column,
  issues,
  columnRef,
  dropping = false,
  keep,
  children,
}: {
  column: Column;
  issues: Issue[];
  columnRef?: (node: HTMLElement | null) => void;
  dropping?: boolean;
  /**
   * A card dragged over this column from another: shown in addition to the
   * cards the limit shows, so the column keeps showing the same cards around
   * the place it would land.
   */
  keep?: ID | null;
  children: (shown: Issue[]) => ReactNode;
}) {
  const { t } = useTranslation();
  const number = useNumberFormat();
  const headingId = `vec-column-${column.id}`;
  // A visitor among the shown cards is shown in addition to them, rather than pushing the last one out.
  const kept = keep ? issues.findIndex((issue) => issue.id === keep) : -1;
  const shown = issues.slice(0, kept >= 0 && kept <= COLUMN_CARD_LIMIT ? COLUMN_CARD_LIMIT + 1 : COLUMN_CARD_LIMIT);
  return (
    <section
      ref={columnRef}
      className="vec-column"
      data-dropping={dropping || undefined}
      aria-labelledby={headingId}
    >
      <div className="vec-column__header">
        <h2 id={headingId} className="vec-column__name">
          {/* Column names are user data, not chrome — deliberately not localized. */}
          {column.name}
        </h2>
        <span className="vec-count">{t("board.columnCount", { count: number(issues.length) })}</span>
      </div>
      <div className="vec-column__body">
        {issues.length === 0 && <p className="vec-column__empty">{t("board.columnEmpty")}</p>}
        {children(shown)}
        {issues.length > shown.length && (
          <p className="vec-column__more">
            {t("board.moreIssues", { count: number(issues.length - shown.length) })}
          </p>
        )}
      </div>
    </section>
  );
}
