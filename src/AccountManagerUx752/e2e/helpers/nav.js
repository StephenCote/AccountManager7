/**
 * Navigation through the real UI. Chat, Picture Book, ChapBook, Magic 8, the games and the dev Tests harness
 * are App Panel cards (top bar `apps` button → #!/app → card), not top-bar or flyout buttons.
 */
import { expect } from '@playwright/test';

/** Click the top bar's App Panel button, then the App Panel card for `route` (e.g. '/chat'). */
export async function openAppTool(page, route) {
    const appBtn = page.locator('button[data-top="app"]');
    await expect(appBtn, 'top bar App Panel button').toBeVisible({ timeout: 10000 });
    await appBtn.click();
    const card = page.locator('[data-tool="' + route + '"]');
    await expect(card, 'App Panel card for ' + route).toBeVisible({ timeout: 10000 });
    await card.click();
}

/** Open Chat the way a user does now: top bar → App Panel → Chat. Waits for the #!/chat route. */
export async function openChat(page) {
    await openAppTool(page, '/chat');
    await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
}

// ── Chat layout (features/chat.js, chatbox-style): left sessions sidebar, header with the
// "Conversation panel" toggle + "More chat actions" session menu, right tabbed conversation panel.

/** The left sessions sidebar (open by default; its open state is module-level and survives in-app navigation). */
export function chatSessionsSidebar(page) {
    return page.locator('aside[data-testid="chat-sessions-sidebar"]');
}

/**
 * Make sure the sessions sidebar is showing and return it. It opens by default; if a previous step closed it
 * (state persists across in-app navigation), click the header toggle ("Sessions" when closed).
 */
export async function ensureChatSessionsSidebar(page) {
    const sidebar = chatSessionsSidebar(page);
    const toggle = page.locator('[data-testid="chat-sessions-toggle"]');
    await expect(sidebar.or(toggle).first(), 'chat sessions sidebar or its toggle').toBeVisible({ timeout: 15000 });
    if (!(await sidebar.isVisible().catch(() => false))) {
        await expect(toggle).toHaveAttribute('title', 'Sessions');
        await toggle.click();
    }
    await expect(sidebar).toBeVisible({ timeout: 10000 });
    return sidebar;
}

/** Session rows (ConversationManager.sessionItemView: `div.group.cursor-pointer`) inside the sessions sidebar. */
export function chatSessionRows(page) {
    return chatSessionsSidebar(page).locator('div.group.cursor-pointer');
}

/** The sidebar's "New chat" button (opens the New Chat Session dialog). Ensures the sidebar is open. */
export async function chatNewSessionButton(page) {
    const sidebar = await ensureChatSessionsSidebar(page);
    const btn = sidebar.locator('[data-testid="chat-new-session"]');
    await expect(btn).toBeVisible({ timeout: 15000 });
    return btn;
}

/** The scrollable message area of the active chat (messages column; absent in the empty state). */
export function chatMessageArea(page) {
    return page.locator('div.flex-1.overflow-y-auto:has(> [data-testid="chat-message-column"])').first();
}

/** Open the header session menu ("More chat actions") and return the `.context-menu` locator. */
export async function openChatMenu(page) {
    const menu = page.locator('.context-menu');
    if (await menu.isVisible().catch(() => false)) {
        await page.keyboard.press('Escape');
        await expect(menu).toHaveCount(0);
    }
    await page.locator('button[title="More chat actions"]').click();
    await expect(menu).toBeVisible({ timeout: 5000 });
    return menu;
}

/** Open the session menu and click the item whose title is `title` (e.g. "Edit messages", "Clear history"). */
export async function clickChatMenuItem(page, title) {
    const menu = await openChatMenu(page);
    const item = menu.locator('button[title="' + title + '"]');
    await expect(item, 'session menu item "' + title + '"').toBeVisible({ timeout: 5000 });
    await item.click();
}

/** The right conversation panel. */
export function chatSidePanel(page) {
    return page.locator('aside[data-testid="chat-side-panel"]');
}

/**
 * Open the right conversation panel on tab `id` (settings | context | memories | characters | debug) and return
 * the panel locator. Uses the header "Conversation panel" toggle if the panel is closed.
 */
export async function openChatPanelTab(page, id) {
    const panel = chatSidePanel(page);
    if (!(await panel.isVisible().catch(() => false))) {
        const toggle = page.locator('[data-testid="chat-panel-toggle"]');
        await expect(toggle, 'Conversation panel toggle (needs an active session)').toBeVisible({ timeout: 15000 });
        await toggle.click();
        await expect(panel).toBeVisible({ timeout: 5000 });
    }
    const tab = panel.locator('[data-testid="chat-panel-tab-' + id + '"]');
    await tab.click();
    await expect(tab).toHaveAttribute('aria-selected', 'true');
    return panel;
}
