# Magic8 — implementation status (2026-12-21)

Code reading only. **Nothing was built or run** for this note: no vitest, Playwright or JUnit run.
"Verified in code" = I opened the file and line cited. "Doc claim" = taken from a doc, not re-checked.
Paths are relative to `src/AccountManagerUx752/` unless they start with `src/` or `aiDocs/`.

Design reference: [`archive/Ux7-Magic8.md`](archive/Ux7-Magic8.md) (the Ux7 IIFE implementation;
archived with the deprecated Ux7 tree 2026-12-21; the Ux752 port has no doc of its own). Audio
component background: [`archive/Ux7-audio-components.md`](archive/Ux7-audio-components.md).

## 1. Port — complete at the module level

| Claim | Status | Evidence |
|---|---|---|
| Every Ux7 module ported to ESM | Verified | `src/magic8/` has the same 19 files as Ux7 `client/view/magic8/` (17 modules + `Magic8App.js` + `index.js`), same subfolders |
| Lazy `/magic8` route | Verified | `src/features/biometrics.js:18-33` dynamic `import('../magic8/Magic8App.js')` |
| Menu entry | Verified | `src/features.js:86-87` ("Magic 8", route `/magic8`) |
| Public API | Verified | `src/magic8/index.js:66-73`: `ensureLoaded`, `launchFromChat`, `launchWithConfig`, `launch`, `getReturnContext`; `sessionStorage` keys `magic8Context` (`:28`) and `magic8Return` (`:56-58`) |
| Session config sections | Verified (top level) | Same ten config groups as Ux7 (display, biometrics, audio, images, visuals, imageGeneration, text, voice, recording, director) — `SessionConfigEditor.js:80-111`; section renderers `_render{Audio,Images,Visuals,ImageGen,Text,Voice,Director}Section` `:472-727`, slider helper `_rangeField` `:795`. Field-by-field parity was **not** traced (editor is 809 lines vs 1861 in Ux7). |
| Director prompt | Verified | `SessionDirector.js:146` `GET /chat/config/prompt/prompt.magic8` (served by `ChatService.java:198`), fallback `media/prompts/magic8DirectorPrompt.json` (`:18`, `:174`; file in `public/media/prompts/`). `ChatUtil.java:498-499` deliberately does not seed `prompt.magic8`. |
| Director LLM via "Open Chat" template | Verified (same as Ux7) | `SessionDirector.js:86-89`; Ux7 did the same (`ai/SessionDirector.js:79-82`) |

New in Ux752:
- **Open Chat mode** (a chat session alongside the director): `director.openChatMode` /
  `chatConfigObjectId` (`SessionConfigEditor.js:111`, `:746-749`), `Magic8App.js:98-103`, `:503-512`
  (`_initOpenChat`). Not present in Ux7.
- **`system.connection` diagnostics**: `runDiagnostics` resolves the Open Chat template's connection
  (`SessionDirector.js:805`, `:834-853`), from commit `915a1440`.

## 2. Gaps

- **Server-side STT is gone.** It was already commented out in Ux7 (`Magic8App.js:2138-2211`,
  "disabled — re-enable when server-side STT bug is fixed"); the Ux752 port keeps only the field
  declarations and stop calls (`Magic8App.js:109-110`, `:908-909`, `:1496-1497`). Text input only.
- **`launchFromChat` has no caller** in Ux752 or Ux7 (only its definition in `index.js:27`).
- `Magic8App.js` went from 2390 lines (Ux7) to 1560; what was dropped was not traced.
- Legacy known issues from the Ux7 doc — recording fails silently, `AudioContext` left suspended,
  local LLM ignoring directives, Tailwind z-index layering — are **doc claims, not re-verified** in Ux752.
- Bespoke sliders are an accepted exception to the shared range renderer
  (`aiDocs/KnownIssues.md:210-213`, `:265`).

## 3. Tests (existence only; not run)

- Vitest `src/test/magic8SdConfigDefaults.test.js` — 5 tests: lowercase scheduler defaults, blank
  model/refinerModel skipped in `_buildSdConfigEntity`, denoising scale.
- Playwright `e2e/biometrics.spec.js` — 5 render-only tests (`:46-86`: panel navigation, Start Session
  button, description, sections, no JS errors) + 1 face-analysis REST test (`:99`).
- Playwright `e2e/magic8Connection.spec.js` — connection persistence (`:35`), `runDiagnostics`
  (`:151`: the infrastructure steps up to "Diagnostic chat request" **are** asserted; the five
  behavioural live-LLM passes are logged, not asserted, `:224-240`), makeChat connection (`:243`), one
  live LLM round trip (`:300`).
- **No test starts a session.** Audio synthesis, visuals, the director loop, image generation,
  voice/text sequences, biometric theming and recording have no automated coverage.
