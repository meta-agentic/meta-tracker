import { useEffect, useId, useRef } from "react";
import { createPortal } from "react-dom";
import { useTranslation } from "react-i18next";
import { useModal } from "./useModal";

/**
 * The app's own confirmation, in place of the browser's `confirm()`: an alert
 * dialog that names what will happen, with Cancel focused first so that
 * Enter does not destroy anything. Escape and a click outside cancel.
 */
export function ConfirmDialog({
  title,
  body,
  confirmLabel,
  error,
  busy,
  onConfirm,
  onCancel,
}: {
  title: string;
  body: string;
  confirmLabel: string;
  /** Why the last attempt was refused, said in the dialog. */
  error: string | null;
  busy: boolean;
  onConfirm: () => void;
  onCancel: () => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const rootRef = useRef<HTMLDivElement>(null);
  const panelRef = useRef<HTMLDivElement>(null);
  const cancelRef = useRef<HTMLButtonElement>(null);
  useModal(rootRef, panelRef, onCancel);

  useEffect(() => cancelRef.current?.focus(), []);

  return createPortal(
    <div className="vec-sheet-root" ref={rootRef}>
      <div className="vec-scrim" aria-hidden="true" onClick={onCancel} />
      <div
        ref={panelRef}
        className="vec-dialog"
        role="alertdialog"
        aria-modal="true"
        aria-labelledby={`${id}-title`}
        aria-describedby={`${id}-body`}
        tabIndex={-1}
      >
        <h2 id={`${id}-title`} className="vec-dialog__title">
          {title}
        </h2>
        <p id={`${id}-body`} className="vec-dialog__body">
          {body}
        </p>
        {error && (
          <p className="vec-form__error" role="alert">
            {error}
          </p>
        )}
        <div className="vec-dialog__actions">
          <button ref={cancelRef} type="button" className="vec-button" onClick={onCancel}>
            {t("form.cancel")}
          </button>
          <button type="button" className="vec-button vec-button--danger" disabled={busy} onClick={onConfirm}>
            {confirmLabel}
          </button>
        </div>
      </div>
    </div>,
    document.body,
  );
}
