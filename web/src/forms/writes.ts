import { ApiError, type WireItem } from "../api";
import { toBody, type FormDefinition } from "./definition";
import { check, type Effective, type FieldViolation, type Fields } from "./rules";

/** The violations a refused write carries, and a sentence for a refusal that names no field. */
export function refusal(error: unknown, t: (key: string) => string): { violations: FieldViolation[]; message: string | null } {
  if (error instanceof ApiError && error.problem) {
    if (error.status === 412) return { violations: [], message: t("form.stale") };
    if (error.problem.violations.length > 0) return { violations: error.problem.violations, message: null };
    return { violations: [], message: error.problem.detail ?? error.message };
  }
  return { violations: [], message: error instanceof Error ? error.message : String(error) };
}

/** A prompt's values as the fields a move sends with it, and what the client's own rules say about them. */
export function promptWrite(
  cfg: Effective,
  item: WireItem,
  to: string,
  definition: FormDefinition,
  values: Record<string, string>,
): { fields: Fields; violations: FieldViolation[] } {
  const body = toBody(definition, values, "create");
  const type = typeof item.fields.type === "string" ? item.fields.type : "";
  const violations = check(cfg, {
    op: "move",
    item: { state: item.column, fields: { ...(item.fields as Fields), type } },
    to,
    fields: body.fields,
  });
  return { fields: body.fields, violations };
}
