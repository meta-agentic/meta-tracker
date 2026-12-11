#!/usr/bin/env bash
# Walks a sprint through its life over HTTP, with curl only: create it, put two new items in its
# scope, finish one, start the sprint, complete it, and see the unfinished item go back to the
# backlog while the finished one stays. It also shows two refusals: a second start (409) and a
# sprint write on a workspace bound to a backlog source (409).
#
#   scripts/run-local.sh            # in one terminal: the server with the demo data
#   scripts/sprint-api-demo.sh      # in another
#
# Settings, all optional: VECTIS_URL (http://localhost:${VECTIS_PORT:-8080}), VECTIS_DEMO_WORKSPACE
# (TWO, a workspace the demo data makes) and VECTIS_DEMO_READONLY_WORKSPACE (RO, the bound one).
# Each run makes a new sprint and two new items in the workspace, and changes nothing else. Needs
# curl and node (to read the JSON answers).
set -euo pipefail

base="${VECTIS_URL:-http://localhost:${VECTIS_PORT:-8080}}/api/v1"
ws="${VECTIS_DEMO_WORKSPACE:-TWO}"
ro="${VECTIS_DEMO_READONLY_WORKSPACE:-RO}"
answer="$(mktemp)"
trap 'rm -f "$answer"' EXIT

# Sends $1 to $2 under /api/v1, with the JSON body $3 and the If-Match version $4 when given; prints
# the request, the status and the answer, and leaves the answer in $answer.
call() {
  local method="$1" path="$2" body="${3:-}" version="${4:-}"
  local args=(-sS -o "$answer" -w '%{http_code}' -X "$method" -H 'Vectis-Origin: sprint-demo')
  [ -n "$body" ] && args+=(-H 'Content-Type: application/json' --data-raw "$body")
  [ -n "$version" ] && args+=(-H "If-Match: \"$version\"")
  echo "> $method $path${body:+ $body}${version:+ (If-Match \"$version\")}"
  status="$(curl "${args[@]}" "$base$path")"
  echo "< $status $(cat "$answer")"
  echo
}

# The member $1 (a dotted path) of the last answer.
read_answer() {
  node -e 'const v = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"));
           const x = process.argv[2].split(".").reduce((o, k) => (o == null ? o : o[k]), v);
           console.log(x == null ? "" : x);' "$answer" "$1"
}

# Stops the demo when the last call did not answer $1.
expect() {
  [ "$status" = "$1" ] || { echo "expected $1, got $status; stopping" >&2; exit 1; }
}

echo "== 1. create a sprint in $ws: its key is minted"
call POST "/workspaces/$ws/sprints" '{"name": "Demo sprint", "goal": "Show the sprint API"}'
expect 201
sprint="$(read_answer key)"

echo "== 2. two new items, both put in the sprint's scope"
call POST "/workspaces/$ws/items" '{"title": "Unfinished at the end", "column": "todo"}'
expect 201
open="$(read_answer key)"
call PUT "/workspaces/$ws/sprints/$sprint/items/$open" "" "$(read_answer version)"
expect 200
call POST "/workspaces/$ws/items" '{"title": "Finished in the sprint", "column": "todo"}'
expect 201
finished="$(read_answer key)"
call PUT "/workspaces/$ws/sprints/$sprint/items/$finished" "" "$(read_answer version)"
expect 200

echo "== 3. start the sprint; starting it again is refused"
call POST "/workspaces/$ws/sprints/$sprint/start"
expect 200
call POST "/workspaces/$ws/sprints/$sprint/start"
expect 409

echo "== 4. finish one item: move it to done"
call GET "/workspaces/$ws/items/$finished"
call POST "/workspaces/$ws/items/$finished/move" '{"column": "done"}' "$(read_answer version)"
expect 200

echo "== 5. complete the sprint: the unfinished item goes back to the backlog"
call POST "/workspaces/$ws/sprints/$sprint/complete"
expect 200
call GET "/workspaces/$ws/items/$open"
echo "$open is now in sprint: '$(read_answer sprint)' (empty: the backlog)"
call GET "/workspaces/$ws/items/$finished"
echo "$finished is now in sprint: '$(read_answer sprint)'"
echo

echo "== 6. a workspace bound to a backlog source refuses every sprint write"
call POST "/workspaces/$ro/sprints" '{"name": "Not here"}'
expect 409

echo "Done: sprint $sprint was created, scoped, started and completed."
