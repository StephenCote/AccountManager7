/**
 * Prompt template help (2026-12-29): help icons on the template's Sections label and on a section's
 * Condition and Lines labels open the in-page reference dialog on the right tab.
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

test('prompt template help icons open the conditions / tokens reference', async ({ page }) => {
    let shared = await ensureSharedTestUser(null);
    await login(page, { user: shared.testUserName, password: shared.testPassword });

    let dir = await ensurePath(page.request, 'auth.group', 'data', '~/Chat');
    expect(dir && dir.id, '~/Chat group').toBeTruthy();
    let created = await page.request.post(REST + '/model', {
        data: {
            schema: 'olio.llm.promptTemplate', name: 'e2e-help-' + Date.now(), groupId: dir.id, groupPath: dir.path,
            role: 'system', templateVersion: 1,
            sections: [{ schema: 'olio.llm.promptSection', sectionName: 'alpha', role: 'system', priority: 10, condition: 'useNLP', lines: ['ALPHA'] }]
        }
    });
    expect(created.ok(), 'create template: ' + created.status()).toBeTruthy();
    let oid = (await created.json()).objectId;

    let dialog = page.locator('[data-testid="prompt-template-help"]');
    try {
        await page.goto('/#!/view/olio.llm.promptTemplate/' + oid);
        await expect(page.locator('[data-testid="tle-row"]')).toHaveCount(1, { timeout: 20000 });

        // 1. Template-level icon on the Sections label -> Conditions tab.
        await page.locator('[data-testid="field-help-sections"]').click();
        await expect(dialog).toBeVisible();
        await expect(page.locator('[data-testid="pth-conditions"]')).toContainText('memoryBudget>0');
        let fields = page.locator('[data-testid="pth-field"]');
        expect(await fields.count()).toBeGreaterThan(10);

        // Filter narrows the field table.
        await page.locator('[data-testid="pth-filter"]').fill('useNLP');
        await expect(fields).toHaveCount(1);
        await expect(fields.first()).toContainText('useNLP');

        // Tokens tab.
        await page.locator('[data-testid="pth-filter"]').fill('');
        await page.locator('[data-testid="pth-tab-tokens"]').click();
        await expect(page.locator('[data-testid="pth-tokens"]')).toContainText('${now.date}');
        await expect(page.locator('[data-testid="pth-tokens"]')).toContainText('${system.firstName}');
        await expect(page.locator('[data-testid="pth-tokens"]')).not.toContainText('${population.animals}');
        await page.keyboard.press('Escape');
        await expect(dialog).toHaveCount(0);
        // Escape closes only the dialog; it must not also cancel (navigate away from) the object view.
        await expect(page).toHaveURL(new RegExp(oid));

        // 2. Section editor: Condition icon -> Conditions tab; Lines icon -> Tokens tab.
        await page.locator('[data-testid="tle-row"]').first().locator('[data-testid="tle-edit"]').click();
        let editor = page.locator('[data-testid="tle-editor"]');
        await expect(editor).toHaveCount(1);

        await editor.locator('[data-testid="field-help-condition"]').click();
        await expect(page.locator('[data-testid="pth-conditions"]')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(dialog).toHaveCount(0);
        // Escape closes only the dialog; it must not also cancel (navigate away from) the object view.
        await expect(page).toHaveURL(new RegExp(oid));

        await editor.locator('[data-testid="field-help-lines"]').click();
        await expect(page.locator('[data-testid="pth-tokens"]')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(dialog).toHaveCount(0);
        // Escape closes only the dialog; it must not also cancel (navigate away from) the object view.
        await expect(page).toHaveURL(new RegExp(oid));

        // Clicking the icons must not have changed the section being edited.
        await expect(editor.locator('textarea')).toHaveValue('ALPHA');
        await expect(editor).toHaveCount(1);
    } finally {
        await page.request.delete(REST + '/model/olio.llm.promptTemplate/' + oid);
    }
});
