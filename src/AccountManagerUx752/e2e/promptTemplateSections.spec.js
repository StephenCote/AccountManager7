/**
 * Prompt-template sections: view without editing, expand several, edit several at once (2026-12-26).
 * forms.promptSection opts into tableListEditor's `expandAll` + `multiEdit`.
 *
 * Runs as the shared test user (NEVER admin) on its own throwaway template in ~/Chat, which it deletes.
 * Against Docker: PLAYWRIGHT_BASE_URL=https://127.0.0.1:8898 with `AM7_BACKEND=https://127.0.0.1:9443 npx vite --port 8898`.
 */
import { test, expect } from '@playwright/test';
import { ensureSharedTestUser, ensurePath } from './helpers/api.js';
import { login } from './helpers/auth.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';

test.use({ launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] } });

async function readSections(request, objectId) {
    let resp = await request.post(REST + '/model/search', {
        data: { schema: 'io.query', type: 'olio.llm.promptTemplate', cache: false,
            fields: [{ name: 'objectId', comparator: 'equals', value: objectId }],
            request: ['id', 'objectId', 'name', 'sections'], recordCount: 1 }
    });
    expect(resp.ok(), 'template re-read').toBeTruthy();
    let sr = await resp.json();
    return sr.results[0].sections;
}

test('prompt template sections: expand all, view without editing, edit several at once', async ({ page }) => {
    let shared = await ensureSharedTestUser(null);
    await login(page, { user: shared.testUserName, password: shared.testPassword });

    let dir = await ensurePath(page.request, 'auth.group', 'data', '~/Chat');
    expect(dir && dir.id, '~/Chat group').toBeTruthy();
    let name = 'e2e-sections-' + Date.now();
    let created = await page.request.post(REST + '/model', {
        data: {
            schema: 'olio.llm.promptTemplate', name: name, groupId: dir.id, groupPath: dir.path,
            role: 'system', templateVersion: 1, sectionOrder: ['alpha', 'beta', 'gamma'],
            sections: [
                { schema: 'olio.llm.promptSection', sectionName: 'alpha', role: 'system', priority: 10, lines: ['ALPHA-LINE-1', 'ALPHA-LINE-2'] },
                { schema: 'olio.llm.promptSection', sectionName: 'beta', role: 'system', priority: 20, lines: ['BETA-LINE-1'] },
                { schema: 'olio.llm.promptSection', sectionName: 'gamma', role: 'user', priority: 30, condition: 'memoryBudget', lines: ['GAMMA-LINE-1'] }
            ]
        }
    });
    expect(created.ok(), 'create template: ' + created.status()).toBeTruthy();
    let tpl = await created.json();
    let oid = tpl.objectId;

    try {
        await page.goto('/#!/view/olio.llm.promptTemplate/' + oid);
        let rows = page.locator('[data-testid="tle-row"]');
        await expect(rows).toHaveCount(3, { timeout: 20000 });

        // 1. Every section can be expanded without editing — before, sections had no expand at all.
        await expect(page.locator('[data-testid="tle-expand"]')).toHaveCount(3);
        await page.locator('[data-testid="tle-expand-all"]').click();
        let expanded = page.locator('[data-testid="tle-expanded"]');
        await expect(expanded).toHaveCount(3);
        await expect(expanded.nth(0)).toContainText('ALPHA-LINE-1');
        await expect(expanded.nth(0)).toContainText('ALPHA-LINE-2');
        await expect(expanded.nth(1)).toContainText('BETA-LINE-1');
        await expect(expanded.nth(2)).toContainText('GAMMA-LINE-1');
        await expect(expanded.nth(2)).toContainText('memoryBudget');
        await expect(page.locator('[data-testid="tle-editor"]')).toHaveCount(0);

        // Double-clicking expanded text (to select a word for copying) must not open an editor.
        await expanded.nth(1).getByText('BETA-LINE-1').dblclick();
        await expect(page.locator('[data-testid="tle-editor"]')).toHaveCount(0);

        // Collapse one, the others stay open (independent expansion).
        await rows.nth(0).locator('[data-testid="tle-expand"]').click();
        await expect(expanded).toHaveCount(2);

        // 2. Two editors open at once.
        await rows.nth(0).locator('[data-testid="tle-edit"]').click();
        await rows.nth(1).locator('[data-testid="tle-edit"]').click();
        let editors = page.locator('[data-testid="tle-editor"]');
        await expect(editors).toHaveCount(2);
        await expect(page.locator('[data-testid="tle-save-all"]')).toBeVisible();

        // Change both; cancel alpha (must revert), save beta.
        await editors.nth(0).locator('textarea').fill('ALPHA-CHANGED-BUT-CANCELLED');
        await editors.nth(1).locator('textarea').fill('BETA-EDITED-1\nBETA-EDITED-2');
        await editors.nth(0).locator('[data-testid="tle-cancel"]').click();
        await expect(editors).toHaveCount(1);
        await editors.nth(0).locator('[data-testid="tle-save"]').click();
        await expect(editors).toHaveCount(0);

        await rows.nth(0).locator('[data-testid="tle-expand"]').click();
        await expect(rows.nth(0)).toContainText('ALPHA-LINE-1');
        await expect(rows.nth(0)).not.toContainText('ALPHA-CHANGED');
        await expect(rows.nth(1)).toContainText('BETA-EDITED-2');

        // 3. Edit all / Cancel all.
        await page.locator('[data-testid="tle-edit-all"]').click();
        await expect(editors).toHaveCount(3);
        await page.locator('[data-testid="tle-cancel-all"]').click();
        await expect(editors).toHaveCount(0);

        // 4. Persist the parent and verify on the server: beta edited, alpha untouched, gamma intact.
        await page.locator('button:has(span.material-symbols-outlined:text-is("save"))').first().click();
        await expect.poll(async () => {
            let s = await readSections(page.request, oid);
            let beta = s.find(x => x.sectionName === 'beta');
            return beta ? beta.lines.join('|') : null;
        }, { timeout: 15000 }).toBe('BETA-EDITED-1|BETA-EDITED-2');
        let s = await readSections(page.request, oid);
        expect(s.find(x => x.sectionName === 'alpha').lines).toEqual(['ALPHA-LINE-1', 'ALPHA-LINE-2']);
        expect(s.find(x => x.sectionName === 'gamma').lines).toEqual(['GAMMA-LINE-1']);
        expect(s.length).toBe(3);
    } finally {
        await page.request.delete(REST + '/model/olio.llm.promptTemplate/' + oid);
    }
});
