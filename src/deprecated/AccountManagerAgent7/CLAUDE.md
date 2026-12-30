# AccountManagerAgent7 — Agent Runtime

## MANDATORY rules — read first

Working-discipline rules (NO LYING, honesty, testing) live in **`../.claude/rules/llm-conduct.md`**.
Architecture and layering rules live in **`../.claude/rules/architecture.md`**.

## Role

This module provides the agent runtime layer that interfaces with the LLM services: the chain
executor (`agent/ChainExecutor.java`) and the plan/tool runtime. It uses Objects7's LLM prompt
templates and compliance evaluators (`AccountManagerObjects7/src/main/resources/olio/llm/`) as-is,
and ships its own chain/plan/memory-extraction prompts in `src/main/resources/`
(`chainRoutePrompt.txt`, `chainContextPrompt.txt`, `plan*Prompt.txt`, `memoryExtraction*`).
The chain listener interface `IChainEventListener` lives in Objects7 (`olio/llm/`), not here.

## Design docs

- `CHAIN_PLAN.md` — agent chain design/build plan; its "Status 2026-12-21" section records what is
  implemented, partial, and not started.
