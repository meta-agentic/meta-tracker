// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Locator, type Page } from '@playwright/test';

const vectis = process.env.VECTIS_URL ?? 'http://localhost:8080';

// Editing on the board: dragging a card between columns, renaming it in place and deleting it,
// against the real server on the database holding e2e/seed/forms.sql: DND on the built-in scrum@1
// and DGATE on stage-gate@1. The journeys change their workspaces and run in order; re-seed
// before a second run.

test.describe.configure({ mode: 'serial' });

/** A card's button: its name reads its type, its key and its title, in that order. */
const CARD = /^\S+ [A-Z]+-\d+ /;

function column(page: Page, name: string) {
  return page.getByRole('region', { name, exact: true });
}

function cards(scope: Page | Locator) {
  return scope.getByRole('button', { name: CARD });
}

function card(scope: Page | Locator, title: string) {
  const escaped = title.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return scope.getByRole('button', { name: new RegExp(`${CARD.source}${escaped}`) });
}

async function item(page: Page, key: string) {
  const workspace = key.split('-')[0];
  return page.request.get(`${vectis}/api/v1/workspaces/${workspace}/items/${key}`);
}

/**
 * Drags `from` by its middle, as a mouse does, and lets go at (x, y); `held` runs while the card
 * is held there. The card that follows the pointer must start exactly over the card picked up.
 */
async function drag(page: Page, from: Locator, x: number, y: number, held?: () => Promise<void>) {
  const box = (await from.boundingBox())!;
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width / 2 + 12, box.y + box.height / 2, { steps: 4 });
  const lifted = (await page.locator('.vec-card-overlay').boundingBox())!;
  expect(Math.abs(lifted.x - (box.x + 12))).toBeLessThanOrEqual(1);
  expect(Math.abs(lifted.y - box.y)).toBeLessThanOrEqual(1);
  await page.mouse.move(x, y, { steps: 20 });
  await held?.();
  await page.mouse.up();
  // The drag is over once the card that followed the pointer has settled and gone. The sensor
  // swallows clicks for 50 ms after a drop; that settling takes longer, so a click after it counts.
  await expect(page.locator('.vec-card-overlay')).toHaveCount(0);
}

test('scrum: a card dragged between two cards of another column lands there, and stays there after a reload', async ({ page }) => {
  await page.goto(`${vectis}/?ws=DND`);
  const second = card(page, 'Second to do');
  await expect(page.getByRole('button', { name: 'Move DND-1', exact: true })).toBeAttached();
  const target = (await second.boundingBox())!;

  const order = ['First to do', 'Drag me to To Do', 'Second to do'];
  await drag(page, card(page, 'Drag me to To Do'), target.x + target.width / 2, target.y + target.height * 0.25, async () => {
    // While held, its faded place is in To Do, between the cards it will land between.
    await expect(cards(column(page, 'To Do'))).toHaveText(order.map((t) => new RegExp(t)));
    await expect(column(page, 'To Do').locator('[data-dragging]')).toHaveCount(1);
    await expect(card(column(page, 'Backlog'), 'Drag me to To Do')).toHaveCount(0);
  });

  await expect(cards(column(page, 'To Do'))).toHaveText(order.map((t) => new RegExp(t)));
  await expect.poll(async () => (await (await item(page, 'DND-1')).json()).version).toBe(2);
  expect(await (await item(page, 'DND-1')).json()).toMatchObject({ column: 'todo', rank: 'ai' });

  await page.reload();
  await expect(cards(column(page, 'To Do'))).toHaveText(order.map((t) => new RegExp(t)));
});

test('scrum: a card moves from the keyboard, and each step is announced', async ({ page }) => {
  await page.goto(`${vectis}/?ws=DND`);
  const live = page.locator('[id^="DndLiveRegion"]');
  const handle = page.getByRole('button', { name: 'Move DND-2', exact: true });
  await expect(handle).toHaveAttribute('aria-roledescription', 'draggable card');

  await handle.focus();
  await page.keyboard.press('Space');
  await expect(live).toHaveText('Picked up DND-2, in Backlog at position 1.');
  // Just after the pick-up the board measures where its columns are; until it has, an arrow key
  // has nowhere to go and does nothing. A person is never that quick; a test presses again.
  await expect(async () => {
    await page.keyboard.press('ArrowRight');
    await expect(live).toHaveText(/^DND-2 is over To Do, at position \d\.$/, { timeout: 1000 });
  }).toPass();
  await page.keyboard.press('Space');
  await expect(live).toHaveText(/^DND-2 dropped in To Do at position \d\.$/);

  await expect(card(column(page, 'To Do'), 'Move me from the keyboard')).toBeVisible();
  await expect.poll(async () => (await (await item(page, 'DND-2')).json()).column).toBe('todo');
});

test('scrum: a card dropped under the last card a long column shows joins the ones it does not show', async ({ page }) => {
  // Tall enough to show In Review's 50 cards and its "+N more" line without scrolling.
  await page.setViewportSize({ width: 1800, height: 5200 });
  await page.goto(`${vectis}/?ws=DND`);
  const review = column(page, 'In Review');
  await expect(review.getByText('+5 more')).toBeVisible();
  // The cards take a drag once the editable board has loaded: their handles say so.
  await expect(page.getByRole('button', { name: 'Move DND-3', exact: true })).toBeAttached();
  const more = (await review.getByText('+5 more').boundingBox())!;

  await drag(page, card(page, 'Into the long column'), more.x + more.width / 2, more.y + more.height / 2);

  await expect(review.getByText('+6 more')).toBeVisible();
  await expect.poll(async () => (await (await item(page, 'DND-3')).json()).column).toBe('in-review');
  // Between the 50th card (r50) and the 51st (r51): the first of the cards the column does not show.
  expect((await (await item(page, 'DND-3')).json()).rank).toBe('r50i');
});

test('stage-gate: a drop on Gate 1 asks for the business case; Cancel leaves the card, the prompt moves it', async ({ page }) => {
  await page.goto(`${vectis}/?ws=DGATE`);
  const gate = column(page, 'Gate 1: go to development');
  await expect(page.getByRole('button', { name: 'Move DGATE-1', exact: true })).toBeAttached();
  const empty = (await gate.getByText('No items').boundingBox())!;

  await drag(page, card(page, 'Enter the Baltic market'), empty.x + empty.width / 2, empty.y + empty.height / 2);
  let prompt = page.getByRole('dialog', { name: 'Move DGATE-1 to Gate 1: go to development' });
  await expect(prompt.getByRole('textbox')).toHaveCount(1);
  await prompt.getByRole('button', { name: 'Cancel' }).click();
  await expect(prompt).toBeHidden();
  await expect(card(column(page, 'Scoping'), 'Enter the Baltic market')).toBeVisible();
  expect(await (await item(page, 'DGATE-1')).json()).toMatchObject({ column: 'scoping', version: 1 });

  await drag(page, card(page, 'Enter the Baltic market'), empty.x + empty.width / 2, empty.y + empty.height / 2);
  prompt = page.getByRole('dialog', { name: 'Move DGATE-1 to Gate 1: go to development' });
  await prompt.getByLabel(/^Business case/).fill('A market worth entering');
  await prompt.getByRole('button', { name: 'Move to Gate 1: go to development' }).click();
  await expect(prompt).toBeHidden();
  await expect(card(gate, 'Enter the Baltic market')).toBeVisible();
  expect(await (await item(page, 'DGATE-1')).json()).toMatchObject({
    column: 'gate-1',
    version: 2,
    fields: { businessCase: 'A market worth entering' },
  });
});

test('scrum: a card is renamed in place', async ({ page }) => {
  await page.goto(`${vectis}/?ws=DND`);
  await page.getByRole('button', { name: 'Rename DND-6', exact: true }).click();
  const title = page.getByRole('textbox', { name: 'Title' });
  await expect(title).toHaveValue('Rename me');
  await title.fill('Renamed in place');
  await title.press('Enter');

  await expect(title).toBeHidden();
  await expect(card(column(page, 'In Progress'), 'Renamed in place')).toBeVisible();
  await expect(page.getByRole('button', { name: 'Rename DND-6', exact: true })).toBeFocused();
  expect(await (await item(page, 'DND-6')).json()).toMatchObject({ title: 'Renamed in place', version: 2 });
});

test('scrum: a card is deleted after the app asks', async ({ page }) => {
  let asked = false;
  page.on('dialog', (dialog) => {
    asked = true;
    void dialog.dismiss();
  });
  await page.goto(`${vectis}/?ws=DND`);
  await page.getByRole('button', { name: 'Delete DND-7', exact: true }).click();
  const confirm = page.getByRole('alertdialog', { name: 'Delete DND-7?' });
  await expect(confirm).toContainText('“Delete me” will be deleted');
  await expect(confirm.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await confirm.getByRole('button', { name: 'Delete' }).click();

  await expect(confirm).toBeHidden();
  await expect(card(page, 'Delete me')).toHaveCount(0);
  expect((await item(page, 'DND-7')).status()).toBe(404);
  expect(asked).toBe(false);
});

test('scrum: a rename after someone else changed the card says so and shows their title', async ({ page }) => {
  await page.goto(`${vectis}/?ws=DND`);
  await expect(page.getByRole('button', { name: 'Rename DND-8', exact: true })).toBeAttached();
  // Someone else renames it after the board was loaded.
  const theirs = await page.request.patch(`${vectis}/api/v1/workspaces/DND/items/DND-8`, {
    data: { title: 'Their title' },
    headers: { 'If-Match': '"1"' },
  });
  expect(theirs.status()).toBe(200);

  await page.getByRole('button', { name: 'Rename DND-8', exact: true }).click();
  const title = page.getByRole('textbox', { name: 'Title' });
  await title.fill('My title');
  await title.press('Enter');

  await expect(page.getByRole('alert')).toContainText('Someone else changed this item since you opened it.');
  await expect(title).toHaveValue('Their title');
  expect(await (await item(page, 'DND-8')).json()).toMatchObject({ title: 'Their title', version: 2 });
});

test('a workspace imported from its source shows no handle, Rename or Delete on its cards', async ({ page }) => {
  await page.goto(`${vectis}/?ws=RO`);
  await expect(page.getByRole('note')).toContainText('read-only');
  await expect(card(page, 'Changed at the source')).toBeVisible();
  await expect(page.getByRole('button', { name: /^(Move|Rename|Delete) RO-1$/ })).toHaveCount(0);
});
