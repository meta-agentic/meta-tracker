-- Sprint keys for sprints made in Vectis. A sprint an import brings keeps the key its source gives
-- it; a sprint made here is `<workspace key>-S<n>`, n drawn from a per-workspace counter under the
-- workspace row lock the write path holds, as an item's key is drawn from `item_seq` (V7). Every
-- sprint then has a key, so the API names a sprint by its key in paths, as it names an item.

-- The number in a sprint key of the workspace's own form, `<workspace key>-S<n>` with n of 1 to 18
-- digits, or null for a key of any other form. Compared as text, as item_key_number does, so
-- nothing in a key can act as a pattern.
create function sprint_key_number(sprint_key text, workspace_key text) returns bigint
    language sql immutable as $$
    select case
             when starts_with(sprint_key, workspace_key || '-S')
              and substring(sprint_key from length(workspace_key) + 3) ~ '^[0-9]{1,18}$'
             then substring(sprint_key from length(workspace_key) + 3)::bigint
           end
$$;

-- The number in the last sprint key minted for the workspace, never behind the highest number among
-- the sprints of its boards.
alter table workspace add column sprint_seq bigint not null default 0;

update workspace w
   set sprint_seq = coalesce((select max(sprint_key_number(s.key, w.key))
                                from sprint s
                                join board b on b.id = s.board_id
                               where b.workspace_id = w.id), 0);

-- A sprint made here before this migration has no key: it takes the next numbers of its workspace,
-- oldest first (its id is time-ordered), and keeps its name.
with numbered as (
    select s.id,
           w.key || '-S' || (w.sprint_seq + row_number() over (partition by w.id order by s.id)) as key
      from sprint s
      join board b on b.id = s.board_id
      join workspace w on w.id = b.workspace_id
     where s.key is null
)
update sprint s
   set key = numbered.key
  from numbered
 where numbered.id = s.id;

update workspace w
   set sprint_seq = coalesce((select max(sprint_key_number(s.key, w.key))
                                from sprint s
                                join board b on b.id = s.board_id
                               where b.workspace_id = w.id), 0);

alter table sprint alter column key set not null;

-- Every insert keeps the counter up with the keys it brings, whichever writer it comes from (the
-- import, a seed), as item_advance_key_counter does for items. Keys never change once written, so
-- an update needs no such trigger.
create function sprint_advance_key_counter() returns trigger
    language plpgsql as $$
begin
    update workspace w
       set sprint_seq = brought.highest
      from (select b.workspace_id, max(sprint_key_number(s.key, ws.key)) as highest
              from inserted s
              join board b on b.id = s.board_id
              join workspace ws on ws.id = b.workspace_id
             group by b.workspace_id) brought
     where w.id = brought.workspace_id
       and w.sprint_seq < brought.highest;
    return null;
end
$$;

create trigger sprint_advance_key_counter
    after insert on sprint
    referencing new table as inserted
    for each statement execute function sprint_advance_key_counter();
