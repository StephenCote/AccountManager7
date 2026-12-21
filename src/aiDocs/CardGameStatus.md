# Card Game — implementation status (2026-12-21)

Code reading only. **Nothing was built or run** for this note: no vitest, Playwright or JUnit run.
"Verified in code" = I opened the file and line cited. "Doc claim" = taken from a doc, not re-checked.
Paths are relative to `src/AccountManagerUx752/` unless they start with `src/` or `aiDocs/`.

Specs (archived with the deprecated Ux7 tree on 2026-12-21):
- v2 deck game: [`archive/Ux7-cardGame-v2.md`](archive/Ux7-cardGame-v2.md), themes
  [`archive/Ux7-cardGame-v2-themes.md`](archive/Ux7-cardGame-v2-themes.md) — still authoritative for v2.
- v3 redesign: [`archive/Ux7-cardGame-v3.md`](archive/Ux7-cardGame-v3.md) — **unbuilt**; the only v3 spec.
- Pre-v2 world-map RPG UI: [`archive/Ux7-cardGame-worldmap.md`](archive/Ux7-cardGame-worldmap.md);
  its WebSocket plan [`archive/Ux7-websocket-cardgame-plan.md`](archive/Ux7-websocket-cardgame-plan.md);
  underlying design [`RPG.md`](RPG.md).
- Ux7 → Ux752 correction plan: [`archive/cardGameCorrection.md`](archive/cardGameCorrection.md).

## 1. v2 deck game in Ux752 — ported

| Claim | Status | Evidence |
|---|---|---|
| Module-for-module ESM port of Ux7 `client/view/cardGame/` | Verified | 35 `.js` files under `src/cardGame/`; Ux7 has 35. Only differences: Ux7 `index.js` (IIFE loader) has no counterpart; Ux752 adds `state/gameDefTransform.js`. |
| `cardGame-v2.css` loaded | Verified | lazy `import('../styles/cardGame-v2.css')` at `src/features/cardGame.js:18` |
| Test mode restored and wired | Verified | `src/cardGame/test/testMode.js` (3279 lines); imported `CardGameApp.js:44`, `initTestMode(NS)` `:181`, rendered `:262` |
| Craft flavor restored | Verified | `state/gameState.js:1503` (`" [Crafted by " + owner.name + "]"`) |
| Trade failure reason restored | Verified | `state/gameState.js:1437-1438` |
| Debug logging reduced, not fully restored | Verified | `state/gameState.js` has 5 `console.log` vs 111 in Ux7 — matches the plan's "restore key ones only" (`archive/cardGameCorrection.md:258-259`) |
| Print/ZIP export ported but disabled | Verified + doc claim | `designer/exportPipeline.js` exists; `html2canvas` / `jszip` absent from `package.json`; adding them is Stephen's call (`aiDocs/KnownIssues.md:97-99`) |
| Rewards stub fallback | Verified | `engine/combat.js:414-416` `require_encounters()` returns a stub "that generates basic rewards" when the encounters module is not injected |
| Initiative / Cleanup phase UIs never render | Doc claim | `aiDocs/PictureBookV3Implementation.md:4294` row 14 (`NS.UI.InitiativePhaseUI` looked up, only `NS.UI.PhaseUI` registered) — not re-checked here |

The game is REST-only. `src/core/gameStream.js` exists and is registered as
`page.components.gameStream` (`src/main.js:68-69`), but push routing in `src/core/pageClient.js:488`
checks `page.gameStream`, which is initialised `undefined` (`:922`) and never assigned — so that
branch cannot fire. No Ux752 view calls `gameStream`.

## 2. v3 — not built

Verified absent: `constants/gameConstants.js:156-159` still defines v2 phases including `EQUIP`;
`state/gameState.js:234` still uses `pot: [], roundLoot: []` (v3.5 replaces the pot with a loot box);
no `lootBox` symbol under `src/cardGame/`. None of phases v3.1-v3.9 (`archive/Ux7-cardGame-v3.md:1654-1823`)
is implemented. The v3 issue tables A/B/C (`:1861-1895`) remain open as far as checked; e.g. C-1
`navigateBack` is still a stub at `services/themes.js:718` (the spec cites the old Ux7 line `:677`).
Note B-5 ("print & export not implemented") is now partly stale — export is ported but disabled (§1).

## 3. Pre-v2 world-map game — no Ux752 view

Ux7 `deprecated/AccountManagerUx7/client/view/bak/cardGame.js` has no Ux752 equivalent (verified: no
world-map view under `src/`). `workflows/startGameWithCharacter.js:18-19` records the same gap: only
this old game consumed the character hand-off. Its WebSocket plan: Phase 1 exists
(`Service7 sockets/GameStreamHandler.java`, `rest/services/GameService.java`, Objects7
`olio/GameEventNotifier.java`, `IGameEventHandler.java`; Ux7 `bak/cardGame.js:167`
`USE_WEBSOCKET_STREAMING`); Phase 3 Overwatch push was never wired (`GameEventNotifier` is referenced
only by `GameStreamHandler`).

## 4. Tests (existence only; not run)

- Vitest: `src/test/cardGameGameDef.test.js`, `cardGameLlmDelegation.test.js`,
  `cardGameSdRestoreGuard.test.js`, `exportPipelineBack.test.js`.
- Playwright: `e2e/cardGame.spec.js`, `e2e/cardGameBuilderFlow.spec.js`, `e2e/cardGameOverlays.spec.js`
  (plus `games.spec.js`, `startGameWithCharacter.spec.js` for menus/hand-off).
- **Two tests cannot fail.** `e2e/cardGame.spec.js:393` ("craft flavor text is restored") and `:419`
  ("trade failure reason property is restored") return `true` from every branch of their
  `page.evaluate` — including the `catch` — and never inspect the code or behaviour they name. They
  test only that the route loads. They are not evidence for the craft/trade fixes.
- **No automated gameplay coverage.** Nothing plays a round. The correction-plan checklist items
  §4.4-4.12 and §4.14-4.18 (`archive/cardGameCorrection.md:290-408`: initialization, combat, campaign,
  status effects, designer, …) have no test. Existing e2e checks are render, endpoint-liveness, CSS,
  screen-switch and deck-save/migration tests.
