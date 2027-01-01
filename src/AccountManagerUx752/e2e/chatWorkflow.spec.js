/**
 * Chat Workflow end to end (ChatWorkflowDesign §8, deployed stack), as the SHARED TEST USER (never admin):
 *
 *   1. Chat Workflows list → New workflow in ~/Chat/Workflows (UI dialog).
 *   2. Editor: change the memory.recall step params (memoryBudget 321, memoryRecallMinSimilarity 0.6) and the
 *      prompt.compose params (extraTokens {"wfToken":"ZEBRA-42"}) through the catalog-generated step forms; Save.
 *   3. The chat config form shows the Workflow picker (General tab); attach the workflow to the session through the
 *      chat Settings tab Workflow entity-selector row (ObjectPicker; UAT 2), then clear and re-pick the override.
 *   4. Send one real turn (POST /rest/chat/text, buffer mode — the Docker WebSocket is stubbed, see troubleshooting.md).
 *   5. The trace (GET /rest/chat/workflow/session/{oid}) and the LLM Debug "Workflow trace" in the UI show the turn ran
 *      the attached workflow with the edited params.
 *
 * Live LLM: opt-in with E2E_LLM_LIVE=1, run with --workers=1. Quote the [e2e-llm] and [SERVICE-GATE] lines.
 * Self-cleaning: deletes the workflow, the session and the chat config it created.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { randomUUID } from 'crypto';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser, ensureChatConfig, ensurePath, requireServices, resolveChatRoute, deleteObject } from './helpers/api.js';
import { ensureChatSessionsSidebar } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');

async function apiCtx(creds) {
    const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    const lr = await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
    expect(lr.ok(), 'shared-user REST login').toBe(true);
    return ctx;
}

async function findNamed(ctx, type, name, orgId, fields) {
    const r = await ctx.post(REST + '/model/search', { data: { schema: 'io.query', type, cache: false, recordCount: 1,
        request: fields || ['id', 'objectId', 'name'],
        fields: [{ name: 'name', comparator: 'equals', value: name }, { name: 'organizationId', comparator: 'equals', value: orgId }] } });
    expect(r.ok(), 'search ' + type).toBe(true);
    const res = (await r.json()).results || [];
    return res.length ? res[0] : null;
}

function stepOf(wf, type) {
    return (wf.steps || []).find((s) => s.stepType === type);
}

test.describe('Chat Workflow — create, edit params, attach, real turn, trace', () => {
    test.skip(!process.env.E2E_LLM_LIVE, 'live LLM test — set E2E_LLM_LIVE=1 and run with --workers=1');

    let creds, orgId, wfName, wfOid, cfgName, cfg, session, pcfg;

    test.beforeAll(async ({ request }) => {
        creds = await ensureSharedTestUser(request);
        await requireServices(test, ['llm']);
        await resolveChatRoute();
        const sfx = randomUUID().slice(0, 8);
        wfName = 'e2e-wf-' + sfx;
        cfgName = await ensureChatConfig(request, null, { configName: 'e2e-chat-workflow-' + sfx });
        expect(cfgName, 'chat config for the turn').toBeTruthy();
        const ctx = await apiCtx(creds);
        try {
            const chatDir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
            orgId = chatDir.organizationId;
            cfg = await findNamed(ctx, 'olio.llm.chatConfig', cfgName, orgId);
            expect(cfg && cfg.objectId, 'chat config ' + cfgName).toBeTruthy();
        } finally {
            await ctx.dispose();
        }
    });

    test.afterAll(async () => {
        if (!creds) return;
        const ctx = await apiCtx(creds);
        try {
            if (session && session.objectId) await deleteObject(ctx, 'olio.llm.chatRequest', session.objectId);
            if (wfOid) await deleteObject(ctx, 'olio.llm.workflow', wfOid);
            if (cfg && cfg.objectId) await deleteObject(ctx, 'olio.llm.chatConfig', cfg.objectId);
            console.log('[chatWorkflow] cleanup workflow=' + wfOid + ' session=' + (session && session.objectId) + ' config=' + (cfg && cfg.objectId));
        } finally {
            await ctx.dispose();
        }
    });

    test('UI create + edit + attach, then a real turn runs it with the edited params', async ({ page }) => {
        test.setTimeout(480000);
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));
        await login(page, { user: creds.testUserName, password: creds.testPassword });

        // 1. List → New workflow in ~/Chat/Workflows (where the Settings-tab picker opens).
        await page.goto('/#!/chat/workflows');
        await expect(page.locator('[data-testid="wf-list"]')).toBeVisible({ timeout: 20000 });
        await page.locator('[data-testid="wf-new"]').click();
        await page.locator('[data-testid="wf-name-input"]').fill(wfName);
        await page.locator('[data-testid="wf-group-input"]').fill('~/Chat/Workflows');
        await page.locator('[data-testid="wf-name-confirm"]').click();
        await page.waitForURL(/#!\/chat\/workflow\/[0-9a-f-]+/, { timeout: 20000 });
        wfOid = page.url().split('/chat/workflow/')[1];
        await expect(page.locator('[data-testid="wf-title"]')).toHaveText(wfName, { timeout: 20000 });
        // W2 standard: command, citations, pairHistory, event, relationship, recall, compose, timeline, generate, policy,
        // save, episode, title, gossip.
        await expect(page.locator('[data-testid="wf-node"]')).toHaveCount(14);

        // 2. Edit memory.recall params through the catalog form.
        await page.locator('[data-testid="wf-node"][data-type="memory.recall"]').click();
        const form = page.locator('[data-testid="wf-step-form"]');
        await expect(form).toHaveAttribute('data-key', 'recall');
        const sim = form.locator('input[name="param_memoryRecallMinSimilarity_num"]');
        await expect(sim, 'recall cutoff shows the recommended default').toHaveValue('0.45');
        await form.locator('input[name="param_memoryBudget_num"]').fill('321');
        await sim.fill('0.6');

        // ...and the template/token handling step (prompt.compose).
        await page.locator('[data-testid="wf-node"][data-type="prompt.compose"]').click();
        await expect(form).toHaveAttribute('data-key', 'compose');
        await form.locator('[data-param="extraTokens"]').fill('{"wfToken":"ZEBRA-42"}');
        await expect(page.locator('[data-testid="wf-dirty"]')).toBeVisible();
        await page.locator('[data-testid="wf-save"]').click();
        await expect(page.locator('[data-testid="wf-dirty"]')).toHaveCount(0, { timeout: 20000 });
        await expect(page.locator('[data-testid="wf-status"]')).toHaveText('valid');

        const ctx = await apiCtx(creds);
        try {
            const full = await (await ctx.get(REST + '/model/olio.llm.workflow/' + wfOid + '/full')).json();
            expect(String(full.groupPath)).toMatch(/\/Chat\/Workflows$/);
            const recallP = JSON.parse(stepOf(full, 'memory.recall').params || '{}');
            const composeP = JSON.parse(stepOf(full, 'prompt.compose').params || '{}');
            console.log('[chatWorkflow] saved recall=' + JSON.stringify(recallP) + ' compose=' + JSON.stringify(composeP));
            expect(recallP.memoryBudget).toBe(321);
            expect(recallP.memoryRecallMinSimilarity).toBe(0.6);
            expect(composeP.extraTokens).toBe('{"wfToken":"ZEBRA-42"}');

            // 3a. The chat config form carries the Workflow picker on its General tab.
            await page.goto('/#!/view/olio.llm.chatConfig/' + cfg.objectId);
            await expect(page.locator('label.field-label', { hasText: 'Workflow' }).first()).toBeVisible({ timeout: 20000 });
            await expect(page.locator('input[name="memoryBudget"]')).toHaveCount(0);

            // 3b. A session on that config; attach the workflow through the chat Settings tab override.
            const promptDir = await ensurePath(ctx, 'auth.group', 'data', '~/Prompts');
            const pcName = 'e2e-chat-workflow-prompt';
            pcfg = await findNamed(ctx, 'olio.llm.promptConfig', pcName, orgId);
            if (!pcfg) {
                const pc = await ctx.post(REST + '/model', { data: { schema: 'olio.llm.promptConfig', name: pcName, groupId: promptDir.id, groupPath: promptDir.path,
                    system: ['You are a helpful assistant. Answer in one short sentence.'] } });
                expect(pc.ok(), 'create promptConfig HTTP ' + pc.status()).toBe(true);
                pcfg = await findNamed(ctx, 'olio.llm.promptConfig', pcName, orgId);
            }
            expect(pcfg && pcfg.objectId, 'promptConfig').toBeTruthy();
            const name = 'e2e-wf-session-' + randomUUID().slice(0, 8);
            const nr = await ctx.post(REST + '/chat/new', { data: { schema: 'olio.llm.chatRequest', name,
                chatConfig: { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId },
                promptConfig: { schema: 'olio.llm.promptConfig', id: pcfg.id, objectId: pcfg.objectId } } });
            expect(nr.status(), '/chat/new').toBe(200);
            session = await nr.json();

            await page.goto('/#!/chat');
            await page.waitForTimeout(2000);
            const cancel = page.locator('div.fixed.inset-0 button:has-text("Cancel")').first();
            if (await cancel.isVisible({ timeout: 1500 }).catch(() => false)) await cancel.click();
            const sidebar = await ensureChatSessionsSidebar(page);
            const filter = sidebar.locator('input[placeholder="Filter sessions..."]').first();
            if (await filter.isVisible({ timeout: 3000 }).catch(() => false)) await filter.fill(name);
            await sidebar.locator('div.group.cursor-pointer', { hasText: name }).first().click();
            const toggle = page.locator('[data-testid="chat-panel-toggle"]');
            if ((await toggle.getAttribute('aria-pressed')) !== 'true') await toggle.click();
            await page.locator('[data-testid="chat-panel-tab-settings"]').click();
            const settings = page.locator('[data-testid="chat-workflow-settings"]');
            await expect(settings).toBeVisible({ timeout: 20000 });
            const resolvedEl = settings.locator('[data-testid="chat-workflow-resolved"]');
            const pickRow = settings.locator('[data-testid="chat-workflow-pick"]');
            /// The row names the workflow in use before any override (the library default or the config's).
            await expect(resolvedEl).not.toHaveText(/^(None|…)$/, { timeout: 20000 });
            console.log('[chatWorkflow] settings row before override: ' + (await pickRow.innerText()).replace(/\s+/g, ' '));
            async function pickWf() {
                await pickRow.click();
                const modal = page.locator('div.fixed.inset-0').filter({ has: page.locator('h3') }).last();
                await expect(modal).toBeVisible({ timeout: 15000 });
                const row = modal.locator('tr.tabular-row').filter({ hasText: wfName }).first();
                await expect(row, 'workflow listed in the picker').toBeVisible({ timeout: 20000 });
                await row.click();
                await modal.locator('button:has(span:text("check"))').click();
                await expect(modal).not.toBeVisible({ timeout: 5000 });
                await expect(resolvedEl).toHaveText(wfName, { timeout: 20000 });
                await expect(pickRow).toContainText('this chat');
            }
            await pickWf();
            /// Clear drops the override back to the config's / library workflow; then pick again for the turn.
            await settings.locator('[data-testid="chat-workflow-clear"]').click();
            await expect(resolvedEl).not.toHaveText(wfName, { timeout: 20000 });
            await expect(settings.locator('[data-testid="chat-workflow-clear"]')).toHaveCount(0);
            console.log('[chatWorkflow] settings row after clear: ' + (await pickRow.innerText()).replace(/\s+/g, ' '));
            await pickWf();

            // 4. One real turn.
            const turn = await ctx.post(REST + '/chat/text', { timeout: 400000,
                data: Object.assign({}, session, { uid: randomUUID(), message: 'Say hello in five words.' }) });
            const turnBody = await turn.text();
            console.log('[chatWorkflow] /chat/text HTTP ' + turn.status() + ' ' + turnBody.slice(0, 160).replace(/\s+/g, ' '));
            expect(turn.status(), '/chat/text').toBe(200);

            // 5a. The trace, over REST.
            const info = await (await ctx.get(REST + '/chat/workflow/session/' + session.objectId)).json();
            const trace = info.instance && info.instance.lastTrace;
            expect(trace, 'workflowInstance.lastTrace').toBeTruthy();
            console.log('[chatWorkflow] trace workflow=' + JSON.stringify(trace.workflow) + ' turn=' + trace.turn + ' steps='
                + trace.steps.map((s) => s.key + ':' + s.status).join(','));
            expect(trace.workflow.objectId).toBe(wfOid);
            expect(trace.workflow.source).toBe('session');
            const recallT = trace.steps.find((s) => s.stepType === 'memory.recall');
            const composeT = trace.steps.find((s) => s.stepType === 'prompt.compose');
            expect(recallT.params.memoryBudget).toBe(321);
            expect(recallT.params.memoryRecallMinSimilarity).toBe(0.6);
            expect(composeT.params.extraTokens).toBe('{"wfToken":"ZEBRA-42"}');
            expect(composeT.status).toBe('done');
            expect(trace.steps.find((s) => s.stepType === 'llm.generate').status).toBe('done');
            expect(trace.memoryParams && trace.memoryParams.memoryBudget, 'turn memory params').toBe(321);

            // 5b. The same trace in the UI (LLM Debug tab).
            await page.locator('[data-testid="chat-panel-tab-debug"]').click();
            const tv = page.locator('[data-testid="chat-workflow-trace"]');
            await expect(tv).toBeVisible({ timeout: 20000 });
            await tv.locator('[data-testid="chat-workflow-trace-refresh"]').click();
            await expect(tv.locator('[data-testid="chat-workflow-trace-head"]')).toContainText(wfName, { timeout: 20000 });
            const recallRow = tv.locator('[data-testid="chat-workflow-trace-step"][data-key="recall"]');
            const rp = JSON.parse(await recallRow.getAttribute('data-params'));
            expect(rp.memoryBudget).toBe(321);
            expect(rp.memoryRecallMinSimilarity).toBe(0.6);
            await tv.locator('[data-testid="chat-workflow-trace-step"][data-key="compose"] button').first().click();
            await expect(tv.locator('[data-testid="chat-workflow-trace-step"][data-key="compose"] [data-testid="chat-workflow-trace-params"]'))
                .toContainText('ZEBRA-42');
        } finally {
            await ctx.dispose();
        }
    });
});
