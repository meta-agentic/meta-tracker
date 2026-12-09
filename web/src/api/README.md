# `src/api` — the workspace API client

The SPA's only route to the server. Everything here is transport: the store
(`src/store/`) never sees a wire type, and nothing outside this module builds a
URL or a header.

| File | Responsibility |
| --- | --- |
| `config.ts` | Base URL, default workspace key and timeout, read from `VITE_VECTIS_*`. |
| `http.ts` | The one place a request leaves the client. Timeouts, aborts, status. |
| `wire.ts` | The server's shapes, and the narrowing from `unknown` into them. |
| `client.ts` | The workspace list, then one workspace's reads, plus the snapshot fan-out. |
| `adapter.ts` | Wire shape → the store's `WorkspaceSnapshot`. |
| `useWorkspaces.ts` | The server's workspaces, for the switcher and the picker. |
| `useWorkspaceSync.ts` | Cache-first hydration and the loading/error states. |

The workspace is chosen at run time, not at build time, so one bundle serves any
deployment. `src/store/workspaceRoute.ts` holds the rule: the workspace named by
`?ws=KEY` in the page's URL, else `VITE_VECTIS_WORKSPACE_KEY` as a default, else
the only workspace the server lists, else a picker. A named key the server does
not list is shown as not found beside the picker.

Configuration lives in the environment and nowhere else; `web/.env.example`
documents the variables and carries a value for none of them. The default base
URL is the relative path `/api/v1`, which names no host, so no environment is
baked into the bundle. Authentication is VEC-35: every header is built in one
function in `http.ts`, so it arrives there without a call site changing.

## The contract: VEC-94 under ADR-VEC-05

`client.ts` reads the workspace list and the three VEC-94 resources of one workspace under `/api/v1`, and `wire.ts` decodes them field for field:

- `GET /workspaces`: every workspace, newest first, each `{key, name, template: {key, version}}`.
- `GET /workspaces/{key}`: `{key, name, template: {key, version}}`.
- `GET /workspaces/{key}/boards`: `[{key, name, columns: [{key, name, ordinal, onBoard}]}]`.
- `GET /workspaces/{key}/items?limit=&cursor=`: `{items: [{key, title, board, column, rank, fields, version}], next}`, newest first. `listItems` follows `next` until it is null, 200 items a page (the server's maximum); a cursor handed out twice is a format error rather than an endless loop.

The item forms (VEC-70, `src/forms/`) add the configuration read and VEC-16's writes:

- `GET /workspaces/{key}` also carries `readOnly`: true for a workspace bound to a backlog source, which shows no write control.
- `GET /workspaces/{key}/configuration`: `{revision, effective, ...}`. The forms are drawn from `effective` (its form vocabulary is ADR-VEC-03 amendment 1).
- `GET /workspaces/{key}/items/{item}`: one item with the `version` a write takes back.
- `POST /workspaces/{key}/items` `{title, board?, column?, fields?}`, `PATCH .../items/{item}` `{title?, fields?}` and `POST .../items/{item}/move` `{column, fields?}`. Each write to an existing item sends `If-Match: "<version>"`, and `fields` is a JSON merge patch. A refusal's problem carries `violations` of `{field, message, code?}` (ADR-VEC-05 amendment 1), which `ApiError.problem.violations` holds and the form shows on the input whose path is `field`.

The sprint writes are on the server and not called by the client yet; an agent or a script drives them over HTTP (`scripts/sprint-api-demo.sh` walks through them):

- `GET /workspaces/{key}/sprints/{sprint}`: one sprint, `{key, name, state, start, end, closed, goal, committedPoints, donePoints}`, as the list of the workspace's sprints shows it.
- `POST /workspaces/{key}/sprints` `{name?, board?, goal?, start?, end?}`: 201 with the sprint and its `Location`. Its key is minted as `<workspace key>-S<n>`; a sprint created without a name is named by its key; `start` and `end` are `YYYY-MM-DD`.
- `POST .../sprints/{sprint}/start`: 200 with the sprint, now `ACTIVE`. A sprint that is not planned, or a board that already has an active sprint, is a 409.
- `POST .../sprints/{sprint}/complete` `{moveTo?}`: 200 with the sprint, now `COMPLETED`. Its unfinished items, those not in an end state of the workflow (an item ended without being delivered is finished), go to the open sprint `moveTo` names, or to the backlog without it. A sprint that is not active is a 409; a `moveTo` that names no open sprint of the same board is a 422 on `moveTo`.
- `PUT .../sprints/{sprint}/items/{item}` and `DELETE .../sprints/{sprint}/items/{item}`: put the item in the sprint, or take it out to the backlog. A scope change is a change to the item, so it sends `If-Match: "<version>"` and answers the item with its new ETag. A completed sprint, an item in another sprint that is completed, an item of another board, or removing an item the sprint does not hold, is a 409.

Every sprint write on a workspace with `readOnly: true` is a 409. Each write appends to the workspace's event stream: `sprint.created`, `sprint.started`, `sprint.completed` (then one `item.updated` per item the completion moves), each carrying the sprint with the fields of its HTTP view and its ids and lifecycle instants, and `item.updated` for a scope change. A sprint started without a planned `start` takes the day it starts, as a completed one without `closed` takes the day it completes.

A sprint key is unique in its workspace. An import into a workspace that made sprints of its own never overwrites them: a source sprint with the key of one of them is skipped and reported.

No body carries an id (ADR-VEC-05 §3), so the store's ids are keys: a board's id is its key, an item's id is its key, and a column's id is its key, which is unique within its board, the only scope the store looks a column up in. A column with `onBoard: false` is left off the board; its items stay issues and show in the backlog.

Every error is `application/problem+json` (RFC 9457). `http.ts` reads it into `ApiError.problem` (`type`, `title`, `status`, `detail`) and makes the problem's own sentence the error message, which is what the error state shows. A body that is not a problem leaves the plain status error standing. A 404, such as an unknown workspace, is not retryable, so the error state offers no dead retry.

What the contract leaves open is the `fields` document, and the adapter's reading of it remains an assumption, each fixed in one place in `adapter.ts`:

- **Ordering.** `assignOrders` sorts each column by `rank` and projects to the dense `Issue.order` the selectors sort on, tie-breaking on `key` so the result does not depend on the newest-first response order.
- **Epics.** There is no Epic record. An item with `fields.type === "epic"` (`FIELD.type`, `EPIC_TYPE`) becomes an `Epic`, and every other item points at one by key through `fields.parentId` (`FIELD.parentId`). A parent that is not an epic in the same payload is dropped to `null`.
- **The long tail.** `startDate`, `dueDate`, `storyPoints`, the item type, `labels`, `priority`, `description`, and the links `dependencies` and `relates` (item keys) are read out of `fields`. A list keeps only its distinct non-empty strings; an absent or malformed value is empty or `null`, never guessed.

An item naming a board the response did not carry is dropped, because admitting it would put an unreachable id into `boardIssueIds`.

## Testing

The suite drives the real client, the real decoders and the real adapter over the
recorded transport in `src/test/recordedTransport.ts`. No test starts a server
and none should: the profiling presets must keep running with nothing listening
on the API port. `createGate()` holds a response open so an in-flight state is
observed rather than raced.

Do not give the client a live default host to make a test pass. The recorded
transport is the test double.
