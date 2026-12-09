-- SPDX-License-Identifier: Apache-2.0
-- Two native (writable) workspaces for the item forms journey (tests/forms.spec.ts): FRM on the
-- built-in scrum@1 and GATE on the built-in stage-gate@1, each with one board whose columns are
-- its template's states. Load it after the server has started, as boards.sql is loaded:
--
--   psql -v ON_ERROR_STOP=1 -h <host> -U vectis -d vectis -f e2e/seed/forms.sql
--
-- RO is bound to a backlog source, as an import leaves a workspace, so a client may not write to it.
-- DND (scrum@1) and DGATE (stage-gate@1) are the board editing journey's (tests/board-edit.spec.ts):
-- cards to drag, rename and delete, and an In Review column holding more cards than the board shows.
-- Re-running it replaces these workspaces, so the journeys start again from the same items.

begin;

delete from workspace where key in ('FRM', 'GATE', 'RO', 'DND', 'DGATE');

insert into workspace (id, key, name, template_id, template_version) values
    ('01900000-0000-7000-8000-0000000a0000', 'FRM', 'Forms journey',
     (select id from workflow_template where key = 'scrum' and tenant_id is null), 1),
    ('01900000-0000-7000-8000-0000000b0000', 'GATE', 'Stage-gate journey',
     (select id from workflow_template where key = 'stage-gate' and tenant_id is null), 1);

insert into board (id, workspace_id, key, name) values
    ('01900000-0000-7000-8000-0000000a0b01', '01900000-0000-7000-8000-0000000a0000', 'FRM', 'Delivery'),
    ('01900000-0000-7000-8000-0000000b0b01', '01900000-0000-7000-8000-0000000b0000', 'GATE', 'Portfolio');

insert into board_column (id, board_id, key, name, ordinal, on_board) values
    ('01900000-0000-7000-8000-0000000a0c00', '01900000-0000-7000-8000-0000000a0b01', 'backlog', 'Backlog', 0, true),
    ('01900000-0000-7000-8000-0000000a0c01', '01900000-0000-7000-8000-0000000a0b01', 'todo', 'To Do', 1, true),
    ('01900000-0000-7000-8000-0000000a0c02', '01900000-0000-7000-8000-0000000a0b01', 'in-progress', 'In Progress', 2, true),
    ('01900000-0000-7000-8000-0000000a0c03', '01900000-0000-7000-8000-0000000a0b01', 'in-review', 'In Review', 3, true),
    ('01900000-0000-7000-8000-0000000a0c04', '01900000-0000-7000-8000-0000000a0b01', 'done', 'Done', 4, true),
    ('01900000-0000-7000-8000-0000000a0c05', '01900000-0000-7000-8000-0000000a0b01', 'no-go', 'No Go', 5, false),
    ('01900000-0000-7000-8000-0000000b0c00', '01900000-0000-7000-8000-0000000b0b01', 'idea', 'Idea', 0, true),
    ('01900000-0000-7000-8000-0000000b0c01', '01900000-0000-7000-8000-0000000b0b01', 'scoping', 'Scoping', 1, true),
    ('01900000-0000-7000-8000-0000000b0c02', '01900000-0000-7000-8000-0000000b0b01', 'gate-1', 'Gate 1: go to development', 2, true),
    ('01900000-0000-7000-8000-0000000b0c03', '01900000-0000-7000-8000-0000000b0b01', 'development', 'Development', 3, true),
    ('01900000-0000-7000-8000-0000000b0c04', '01900000-0000-7000-8000-0000000b0b01', 'gate-2', 'Gate 2: go to launch', 4, true),
    ('01900000-0000-7000-8000-0000000b0c05', '01900000-0000-7000-8000-0000000b0b01', 'done', 'Launched', 5, true),
    ('01900000-0000-7000-8000-0000000b0c06', '01900000-0000-7000-8000-0000000b0b01', 'no-go', 'Killed', 6, false);

insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields) values
    ('01900000-0000-7000-8000-0000000a1001', '01900000-0000-7000-8000-0000000a0000',
     '01900000-0000-7000-8000-0000000a0b01', '01900000-0000-7000-8000-0000000a0c00',
     'FRM-1', 'Accounts', 'a', '{"type": "epic", "priority": "high"}'),
    ('01900000-0000-7000-8000-0000000b1001', '01900000-0000-7000-8000-0000000b0000',
     '01900000-0000-7000-8000-0000000b0b01', '01900000-0000-7000-8000-0000000b0c01',
     'GATE-1', 'Enter the Nordic market', 'a', '{"type": "project", "risk": "medium"}'),
    ('01900000-0000-7000-8000-0000000b1002', '01900000-0000-7000-8000-0000000b0000',
     '01900000-0000-7000-8000-0000000b0b01', '01900000-0000-7000-8000-0000000b0c00',
     'GATE-2', 'Second product line', 'b', '{"type": "project"}'),
    ('01900000-0000-7000-8000-0000000b1003', '01900000-0000-7000-8000-0000000b0000',
     '01900000-0000-7000-8000-0000000b0b01', '01900000-0000-7000-8000-0000000b0c01',
     'GATE-3', 'Pilot in one city', 'c', '{"type": "milestone", "targetLaunch": "2027-03-01", "parentId": "GATE-1"}');

insert into workspace (id, key, name, template_id, template_version, source)
values ('01900000-0000-7000-8000-0000000c0000', 'RO', 'Imported workspace',
        (select id from workflow_template where key = 'scrum' and tenant_id is null), 1, 'vault');

insert into board (id, workspace_id, key, name)
values ('01900000-0000-7000-8000-0000000c0b01', '01900000-0000-7000-8000-0000000c0000', 'RO', 'Imported');

insert into board_column (id, board_id, key, name, ordinal, on_board)
values ('01900000-0000-7000-8000-0000000c0c00', '01900000-0000-7000-8000-0000000c0b01', 'todo', 'To Do', 0, true);

insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields)
values ('01900000-0000-7000-8000-0000000c1001', '01900000-0000-7000-8000-0000000c0000',
        '01900000-0000-7000-8000-0000000c0b01', '01900000-0000-7000-8000-0000000c0c00',
        'RO-1', 'Changed at the source', 'a', '{"type": "story"}');

insert into workspace (id, key, name, template_id, template_version) values
    ('01900000-0000-7000-8000-0000000d0000', 'DND', 'Board editing journey',
     (select id from workflow_template where key = 'scrum' and tenant_id is null), 1),
    ('01900000-0000-7000-8000-0000000e0000', 'DGATE', 'Board gate journey',
     (select id from workflow_template where key = 'stage-gate' and tenant_id is null), 1);

insert into board (id, workspace_id, key, name) values
    ('01900000-0000-7000-8000-0000000d0b01', '01900000-0000-7000-8000-0000000d0000', 'DND', 'Delivery'),
    ('01900000-0000-7000-8000-0000000e0b01', '01900000-0000-7000-8000-0000000e0000', 'DGATE', 'Portfolio');

insert into board_column (id, board_id, key, name, ordinal, on_board) values
    ('01900000-0000-7000-8000-0000000d0c00', '01900000-0000-7000-8000-0000000d0b01', 'backlog', 'Backlog', 0, true),
    ('01900000-0000-7000-8000-0000000d0c01', '01900000-0000-7000-8000-0000000d0b01', 'todo', 'To Do', 1, true),
    ('01900000-0000-7000-8000-0000000d0c02', '01900000-0000-7000-8000-0000000d0b01', 'in-progress', 'In Progress', 2, true),
    ('01900000-0000-7000-8000-0000000d0c03', '01900000-0000-7000-8000-0000000d0b01', 'in-review', 'In Review', 3, true),
    ('01900000-0000-7000-8000-0000000d0c04', '01900000-0000-7000-8000-0000000d0b01', 'done', 'Done', 4, true),
    ('01900000-0000-7000-8000-0000000e0c00', '01900000-0000-7000-8000-0000000e0b01', 'idea', 'Idea', 0, true),
    ('01900000-0000-7000-8000-0000000e0c01', '01900000-0000-7000-8000-0000000e0b01', 'scoping', 'Scoping', 1, true),
    ('01900000-0000-7000-8000-0000000e0c02', '01900000-0000-7000-8000-0000000e0b01', 'gate-1', 'Gate 1: go to development', 2, true);

insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields)
select ('01900000-0000-7000-8000-0000000d1' || lpad(n::text, 3, '0'))::uuid,
       '01900000-0000-7000-8000-0000000d0000', '01900000-0000-7000-8000-0000000d0b01', c.id,
       'DND-' || n, t.title, t.rank, '{"type": "story"}'
from (values
    (1, 'backlog', 'Drag me to To Do', 'a'),
    (2, 'backlog', 'Move me from the keyboard', 'b'),
    (3, 'backlog', 'Into the long column', 'c'),
    (4, 'todo', 'First to do', 'a'),
    (5, 'todo', 'Second to do', 'b'),
    (6, 'in-progress', 'Rename me', 'a'),
    (7, 'in-progress', 'Delete me', 'b'),
    (8, 'in-progress', 'Changed behind your back', 'c')
) as t(n, col, title, rank)
join board_column c on c.board_id = '01900000-0000-7000-8000-0000000d0b01' and c.key = t.col;

-- In Review holds 55 cards: the board shows 50, then "+5 more".
insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields)
select ('01900000-0000-7000-8000-0000000d2' || lpad(n::text, 3, '0'))::uuid,
       '01900000-0000-7000-8000-0000000d0000', '01900000-0000-7000-8000-0000000d0b01',
       '01900000-0000-7000-8000-0000000d0c03', 'DND-' || (100 + n), 'Review item ' || n,
       'r' || lpad(n::text, 2, '0'), '{"type": "story"}'
from generate_series(1, 55) as n;

insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields) values
    ('01900000-0000-7000-8000-0000000e1001', '01900000-0000-7000-8000-0000000e0000',
     '01900000-0000-7000-8000-0000000e0b01', '01900000-0000-7000-8000-0000000e0c01',
     'DGATE-1', 'Enter the Baltic market', 'a', '{"type": "project"}'),
    ('01900000-0000-7000-8000-0000000e1002', '01900000-0000-7000-8000-0000000e0000',
     '01900000-0000-7000-8000-0000000e0b01', '01900000-0000-7000-8000-0000000e0c01',
     'DGATE-2', 'Open a second office', 'b', '{"type": "project"}');

commit;
