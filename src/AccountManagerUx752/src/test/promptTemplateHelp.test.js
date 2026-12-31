/**
 * Drift guard for components/promptTemplateHelp.js: the dialog's token and condition-field lists are
 * hand-curated from Objects7, so check them against the Java sources they describe.
 */
import { describe, it, expect } from 'vitest';
import { readFileSync, readdirSync, statSync } from 'fs';
import { resolve, dirname, join } from 'path';
import { fileURLToPath } from 'url';
import { CONDITION_FIELDS, CONDITION_VARS, TOKEN_GROUPS, UNRESOLVED_TOKENS } from '../components/promptTemplateHelp.js';

const __dirname = dirname(fileURLToPath(import.meta.url));
const repoSrc = resolve(__dirname, '..', '..', '..');
const objects7Main = resolve(repoSrc, 'AccountManagerObjects7', 'src', 'main');
const llmJava = resolve(objects7Main, 'java', 'org', 'cote', 'accountmanager', 'olio', 'llm');

/// CONST("key") pairs from TemplatePatternEnumType.java.
function enumTokens() {
    let src = readFileSync(resolve(llmJava, 'TemplatePatternEnumType.java'), 'utf-8');
    let out = {};
    for (let mt of src.matchAll(/^\s*([A-Z0-9_]+)\("([^"]+)"\)/gm)) out[mt[2]] = mt[1];
    return out;
}

function javaFiles(dir, acc) {
    for (let n of readdirSync(dir)) {
        let p = join(dir, n);
        if (statSync(p).isDirectory()) javaFiles(p, acc);
        else if (n.endsWith('.java') && n !== 'TemplatePatternEnumType.java') acc.push(p);
    }
    return acc;
}

describe('promptTemplateHelp token list', () => {
    const tokens = enumTokens();
    const listed = TOKEN_GROUPS.flatMap(g => g.tokens.map(t => t[0]));

    it('parsed the Java enum', () => {
        expect(Object.keys(tokens).length).toBeGreaterThan(50);
    });

    it('lists only tokens that exist in TemplatePatternEnumType', () => {
        let unknown = listed.filter(k => !(k in tokens));
        expect(unknown).toEqual([]);
    });

    it('lists each token once', () => {
        let dup = listed.filter((k, i) => listed.indexOf(k) !== i);
        expect(dup).toEqual([]);
    });

    it('accounts for every enum token (listed or known-unresolved)', () => {
        let missing = Object.keys(tokens).filter(k => !listed.includes(k) && !UNRESOLVED_TOKENS.includes(k));
        expect(missing).toEqual([]);
    });

    it('UNRESOLVED_TOKENS really have no replacement in Objects7, and listed tokens do', () => {
        let all = javaFiles(resolve(objects7Main, 'java'), []).map(f => readFileSync(f, 'utf-8')).join('\n');
        let used = k => new RegExp('TemplatePatternEnumType\\.' + tokens[k] + '\\b').test(all);
        expect(UNRESOLVED_TOKENS.filter(used)).toEqual([]);
        expect(listed.filter(k => !used(k))).toEqual([]);
    });
});

describe('promptTemplateHelp condition fields', () => {
    it('every field exists on olio.llm.chatConfig', () => {
        let model = JSON.parse(readFileSync(resolve(objects7Main, 'resources', 'models', 'olio', 'llm', 'chatConfigModel.json'), 'utf-8'));
        let names = model.fields.map(f => f.name);
        let unknown = CONDITION_FIELDS.map(r => r[0]).filter(n => !names.includes(n));
        expect(unknown).toEqual([]);
    });

    it('every turn variable is one Chat.promptConditionVars puts (ChatMemoryParams constant)', () => {
        let src = readFileSync(resolve(objects7Main, 'java', 'org', 'cote', 'accountmanager', 'olio', 'llm', 'ChatMemoryParams.java'), 'utf-8');
        let chat = readFileSync(resolve(objects7Main, 'java', 'org', 'cote', 'accountmanager', 'olio', 'llm', 'Chat.java'), 'utf-8');
        for (let [name] of CONDITION_VARS) {
            let m = new RegExp('static final String (\\w+)\\s*=\\s*"' + name + '"').exec(src);
            expect(m, name + ' is a ChatMemoryParams constant').toBeTruthy();
            expect(chat).toContain('vars.put(ChatMemoryParams.' + m[1]);
        }
    });
});
