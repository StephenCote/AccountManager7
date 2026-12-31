/**
 * @vitest-environment jsdom
 *
 * Characters tab: "This chat's prompt template doesn't use character fields" (features/chat.js templateCharacterUse).
 *
 * The warning may only show when the template certainly cannot put character text in front of the model. Character text
 * arrives either as ${system.*} / ${user.*} in a section, or as promptConfig content behind a template token (${nlp},
 * ${nlpWarn}, ${episodeRule}, ${scene.auto}, and bare ${dynamicRules} or a selector naming episode / response / revision
 * / nlp). User / assistant intro sections only exist with assist on. Checked against the shipped template resources
 * (AccountManagerObjects7/src/main/resources/olio/llm/templates) and against single-section templates per token.
 */
import { describe, it, expect } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { templateCharacterUse } from '../features/chat.js';

const TPL_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../AccountManagerObjects7/src/main/resources/olio/llm/templates');
function shipped(name) {
    return JSON.parse(fs.readFileSync(path.join(TPL_DIR, 'promptTemplate.' + name + '.json'), 'utf8'));
}
function one(role, line) {
    return { name: 't', sections: [{ sectionName: 's', role, lines: [line] }] };
}

describe('templateCharacterUse (Characters tab template warning)', () => {
    it('returns null without a loaded template', () => {
        expect(templateCharacterUse(null, false)).toBe(null);
        expect(templateCharacterUse({ name: 'x' }, false)).toBe(null);
    });

    it('shipped chat templates all use characters, even with assist off', () => {
        // openChat names characters only through ${dynamicRules} (rules, both characters) and its intros
        expect(templateCharacterUse(shipped('openChat'), false)).toBe(true);
        expect(templateCharacterUse(shipped('memoryChat'), false)).toBe(true);
        expect(templateCharacterUse(shipped('rpg'), false)).toBe(true);
        expect(templateCharacterUse(shipped('sms'), false)).toBe(true);
    });

    it('a template with no character fields at all warns, assist on or off', () => {
        expect(templateCharacterUse(shipped('coding'), false)).toBe(false);
        expect(templateCharacterUse(shipped('coding'), true)).toBe(false);
    });

    it('intro-only character tokens count only with assist on', () => {
        expect(templateCharacterUse(one('user', 'My name is ${user.firstName}.'), false)).toBe(false);
        expect(templateCharacterUse(one('user', 'My name is ${user.firstName}.'), true)).toBe(true);
        expect(templateCharacterUse(one('assistant', '${nlpWarn}'), false)).toBe(false);
        expect(templateCharacterUse(one('assistant', '${nlpWarn}'), true)).toBe(true);
    });

    it('promptConfig-fed tokens that name characters count', () => {
        for (const tok of ['${dynamicRules}', '${nlp}', '${episodeRule}', '${scene.auto}',
            '${dynamicRules:response}', '${dynamicRules:censor,revision}', '${dynamicRules:clarification,episode}', '${dynamicRules:nlp}',
            '${ageGuidance}', '${profileComparison}', '${profile.ageCompat}', '${profile.romanceCompat}', '${firstSecondName}',
            '${perspective}', '${scene}', '${memory.context}', '${memory.relationship}']) {
            expect(templateCharacterUse(one('system', 'RULES: ' + tok), false), tok).toBe(true);
        }
    });

    it('selectors of character-free parts and unrelated tokens do not count', () => {
        for (const tok of ['${dynamicRules:clarification}', '${dynamicRules:censor,clarification}', '${dynamicRules:stayInCharacter}',
            '${censorWarn}', '${rating}', '${memory.count}', '${nlpReminder}', '${nlp.command}', '${scenery}', '${profileX}']) {
            expect(templateCharacterUse(one('system', 'RULES: ' + tok), false), tok).toBe(false);
        }
    });
});
