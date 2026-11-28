/**
 * Drag-and-drop a JSON file onto the name field of a NEW non-data.data object (dragAndDrop: true on
 * promptConfig / promptTemplate / chatConfig / connection). Repro + regression for the report that the
 * drop "doesn't save or indicate the object changed".
 */
import { test, expect } from './helpers/fixtures.js';
import { login, screenshot } from './helpers/auth.js';
import { ensureSharedTestUser, ensurePath, searchByField, deleteObject } from './helpers/api.js';

const NAME_INPUT = 'input[name="name"]';

let shared;
test.beforeAll(async ({ request }) => {
    shared = await ensureSharedTestUser(request);
});

async function dropJsonOn(page, selector, fileName, obj) {
    await page.evaluate(({ selector, fileName, json }) => {
        let el = document.querySelector(selector);
        let dt = new DataTransfer();
        dt.items.add(new File([json], fileName, { type: 'application/json' }));
        for (let type of ['dragenter', 'dragover', 'drop']) {
            el.dispatchEvent(new DragEvent(type, { bubbles: true, cancelable: true, dataTransfer: dt }));
        }
    }, { selector, fileName, json: JSON.stringify(obj) });
}

test('dropping a promptConfig JSON on the new-object name field', async ({ page }) => {
    await login(page, { user: shared.testUserName, password: shared.testPassword });
    let group = await ensurePath(page.request, 'auth.group', 'data', '~/E2E DnD Import');
    expect(group && group.objectId).toBeTruthy();

    await page.goto('/#!/new/olio.llm.promptConfig/' + group.objectId);
    await expect(page.locator(NAME_INPUT).first()).toBeVisible({ timeout: 30000 });

    let name = 'e2e-dnd-' + Date.now().toString(36);
    await dropJsonOn(page, NAME_INPUT, name + '.json', {
        schema: 'olio.llm.promptConfig', name, objectId: 'stale-id', id: 999999, groupPath: '/nowhere',
        system: ['You are a test prompt.']
    });

    // The drop saves immediately and must say so; the started toast is replaced by the result.
    await expect(page.locator('.toast-box:has-text("Imported and saved ' + name + '")')).toBeVisible({ timeout: 15000 });
    await expect(page.locator('.toast-box:has-text("Importing")')).toHaveCount(0, { timeout: 5000 });
    await page.waitForFunction(() => window.location.hash.includes('/view/olio.llm.promptConfig/'), { timeout: 15000 });
    await expect(page.locator(NAME_INPUT).first()).toHaveValue(name, { timeout: 15000 });
    // Saved view: delete is only offered for an existing object
    await expect(page.locator('button:has(span:text("delete_outline"))').first()).toBeVisible();
    await screenshot(page, 'dnd-name-import');

    let rec = await searchByField(page.request, 'olio.llm.promptConfig', 'name', name, ['id', 'objectId', 'name', 'groupId']);
    try {
        expect(rec, 'record should have been created').toBeTruthy();
        expect(rec.groupId, 'imported into the target group, not the JSON\'s groupPath').toBe(group.id);
        let hash = await page.evaluate(() => window.location.hash);
        expect(hash).toContain(rec.objectId);
    } finally {
        if (rec && rec.objectId) await deleteObject(page.request, 'olio.llm.promptConfig', rec.objectId);
    }
});
