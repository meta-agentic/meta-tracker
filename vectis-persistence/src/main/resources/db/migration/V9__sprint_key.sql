-- Sprint keys for sprints made in Vectis. A sprint an import brings keeps the key its source gives
-- it; a sprint made here is `<workspace key>-S<n>`, n drawn from a per-workspace counter under the
-- workspace row lock the write path holds, as an item's key is drawn from `item_seq` (V7). Every
-- sprint then has a key, unique in its workspace, so the API names a sprint by its key in paths,
-- as it names an item.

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

-- A sprint's workspace, its board's, held on the sprint so that a key is unique in the workspace
-- and not only on its board. The pair (board, workspace) must be a board's own, so the two never
-- disagree; an insert that leaves it out takes its board's.
alter table board add constraint board_id_workspace_key unique (id, workspace_id);

alter table sprint add column workspace_id uuid;

update sprint s
   set workspace_id = b.workspace_id
  from board b
 where b.id = s.board_id;

alter table sprint
    alter column workspace_id set not null,
    add constraint sprint_board_workspace_fkey foreign key (board_id, workspace_id)
        references board (id, workspace_id) on delete cascade;

create function sprint_default_workspace() returns trigger
    language plpgsql as $$
begin
    if new.workspace_id is null then
        select workspace_id into new.workspace_id from board where id = new.board_id;
    end if;
    return new;
end
$$;

create trigger sprint_default_workspace
    before insert on sprint
    for each row execute function sprint_default_workspace();

-- Whether an import brought the sprint. An import updates the sprints it brought and never one made
-- here, whatever key that one holds.
alter table sprint add column imported boolean not null default false;

-- Until now only boards were keyed apart, so two boards of one workspace may hold the same key. The
-- oldest keeps it; each later one takes a new number below, as a sprint without a key does.
with repeated as (
    select id, row_number() over (partition by workspace_id, key order by id) as n
      from sprint
     where key is not null
)
update sprint s
   set key = null
  from repeated
 where repeated.id = s.id
   and repeated.n > 1;

-- Before this migration only an import gave a sprint a key.
update sprint set imported = key is not null;

-- The number in the last sprint key minted for the workspace, never behind the highest number among
-- its sprints.
alter table workspace add column sprint_seq bigint not null default 0;

update workspace w
   set sprint_seq = coalesce((select max(sprint_key_number(s.key, w.key))
                                from sprint s
                               where s.workspace_id = w.id), 0);

-- A sprint without a key takes the next numbers of its workspace, oldest first (its id is
-- time-ordered), and keeps its name.
with numbered as (
    select s.id,
           w.key || '-S' || (w.sprint_seq + row_number() over (partition by w.id order by s.id)) as key
      from sprint s
      join workspace w on w.id = s.workspace_id
     where s.key is null
)
update sprint s
   set key = numbered.key
  from numbered
 where numbered.id = s.id;

update workspace w
   set sprint_seq = coalesce((select max(sprint_key_number(s.key, w.key))
                                from sprint s
                               where s.workspace_id = w.id), 0);

-- The key names the sprint in its workspace; unique there, it is unique on each board as well.
alter table sprint
    alter column key set not null,
    drop constraint sprint_board_key_key,
    add constraint sprint_workspace_key_key unique (workspace_id, key);

-- Every insert keeps the counter up with the keys it brings, whichever writer it comes from (the
-- import, a seed), as item_advance_key_counter does for items. Keys never change once written, so
-- an update needs no such trigger.
create function sprint_advance_key_counter() returns trigger
    language plpgsql as $$
begin
    update workspace w
       set sprint_seq = brought.highest
      from (select s.workspace_id, max(sprint_key_number(s.key, ws.key)) as highest
              from inserted s
              join workspace ws on ws.id = s.workspace_id
             group by s.workspace_id) brought
     where w.id = brought.workspace_id
       and w.sprint_seq < brought.highest;
    return null;
end
$$;

create trigger sprint_advance_key_counter
    after insert on sprint
    referencing new table as inserted
    for each statement execute function sprint_advance_key_counter();
