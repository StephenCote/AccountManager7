/**
 * promptTemplateHelp.js — reference dialog for olio.llm.promptTemplate authoring.
 *
 * Two tabs:
 *  - Conditions: the promptSection.condition syntax, exactly as PromptConditionEvaluator
 *    (Objects7 olio/llm/PromptConditionEvaluator.java) parses it, plus the chatConfig fields
 *    worth testing.
 *  - Tokens: the ${...} tokens PromptUtil.getChatPromptTemplate replaces, grouped by pipeline stage.
 *
 * The data is curated by hand from the Java sources. promptTemplateHelp.test.js reads
 * TemplatePatternEnumType.java and chatConfigModel.json from Objects7 and fails if a token or field
 * here does not exist there, or if a new token appears that is neither listed nor in UNRESOLVED_TOKENS.
 * When it fails, update this file to match the Java, not the other way round.
 */
import m from 'mithril';
import { am7model } from '../core/model.js';
import { copyText as copyToClipboard } from './clipboard.js';

/// Condition syntax rows: [example, meaning].
const CONDITION_SYNTAX = [
    ['(empty)', 'Always included.'],
    ['useNLP', 'Truthy check: boolean true, non-empty string, non-empty list, non-zero number, any set enum or record.'],
    ['!useJailBreak', 'Negation. Applies to the whole remaining expression piece: !rating==AO is not(rating==AO).'],
    ['rating==AO', 'Equality, case-insensitive, compared against the field value as text.'],
    ['rating!=E', 'Inequality.'],
    ['scene==null', 'Matches when the field is unset.'],
    ['episodes.size>0', 'List size greater than N (lists only).'],
    ['interactions.size<3', 'List size less than N (lists only).'],
    ['systemCharacter.gender==female', 'Dotted paths read through nested records on the chat config.'],
    ['useNLP&&assist', 'Logical AND.'],
    ['rating==AO||rating==RC', 'Logical OR. Splits before AND, so a&&b||c means (a&&b)||c.']
];

/// Things that silently drop a section rather than raising an error.
const CONDITION_GOTCHAS = [
    'No parentheses, and no numeric comparison other than .size> / .size<. memoryBudget>0 is read as a field literally named "memoryBudget>0", which does not exist, so the section is always dropped. Use the truthy form (memoryBudget) instead.',
    'An unknown or misspelled field resolves to null, so its truthy check is false and the section is dropped with no warning.',
    'When the template is composed without a chat config, every section that has a condition is dropped. This applies to library previews, interaction extraction, and analysis calls that pass no config.',
    'Role is checked before the condition: a section whose role differs from the role being composed is skipped whatever its condition says.',
    'Conditions only include or exclude a section. Order comes from Section Order, then Priority.'
];

/// chatConfig fields useful in conditions: [field, type, note]. Names verified against
/// Objects7 models/olio/llm/chatConfigModel.json by promptTemplateHelp.test.js.
const CONDITION_FIELDS = [
    ['rating', 'enum', 'E, E10, T, M, AO, RC'],
    ['useNLP', 'boolean', 'NLP reinforcement enabled'],
    ['nlpCommand', 'string', 'The phrase NLP reinforces'],
    ['useJailBreak', 'boolean', ''],
    ['assist', 'boolean', 'Reminder/assist text enabled'],
    ['prune', 'boolean', 'History pruning enabled'],
    ['stream', 'boolean', ''],
    ['includeScene', 'boolean', 'Include the scene lines'],
    ['scene', 'string', 'Explicit scene text'],
    ['setting', 'string', 'Setting text, or "random"'],
    ['terrain', 'string', ''],
    ['startMode', 'string', 'none, system, user'],
    ['episodes', 'list', 'Use episodes.size>0'],
    ['interactions', 'list', 'Use interactions.size>0'],
    ['interaction', 'record', 'Current interaction is set'],
    ['systemCharacter', 'record', 'e.g. systemCharacter.gender==female'],
    ['userCharacter', 'record', 'e.g. userCharacter.gender==male'],
    ['systemNarrative', 'record', ''],
    ['userNarrative', 'record', ''],
    ['universeName', 'string', ''],
    ['worldName', 'string', ''],
    ['usePageIndex', 'boolean', ''],
    ['gossipEnabled', 'boolean', ''],
    ['extractInteractions', 'boolean', ''],
    ['complianceCheck', 'boolean', '']
];

/// Turn variables that conditions can test besides chatConfig fields: [name, type, note]. They come from the chat
/// workflow, not the config (Chat.promptConditionVars; names verified against ChatMemoryParams by promptTemplateHelp.test.js).
const CONDITION_VARS = [
    ['memoryBudget', 'int', 'The workflow Memory recall step budget; 0 when that step is off or Prompt compose has Memory tokens off']
];

/// Token groups: { group, note, tokens: [[key, meaning]] }. Keys are TemplatePatternEnumType keys.
const TOKEN_GROUPS = [
    {
        group: 'Date and time',
        note: 'In the browser\'s time zone, falling back to the server\'s. Unlike the rest, these resolve even when no characters are set.',
        tokens: [
            ['now.date', 'e.g. Monday, December 28, 2026'],
            ['now.day', 'e.g. Monday'],
            ['now.time', 'e.g. 11:42 AM CST'],
            ['now.dateTime', 'Date and time'],
            ['now.iso', 'e.g. 2026-12-28T11:42-06:00'],
            ['chat.started', 'When this chat began'],
            ['chat.lastReply', 'When the last reply was saved ("no replies yet" on the first turn)'],
            ['chat.span', 'Start to last reply, e.g. 3 days, 4 hours'],
            ['chat.sinceLast', 'Last reply to now']
        ]
    },
    {
        group: 'Characters',
        note: 'Need both the system and user characters on the chat config.',
        tokens: [
            ['system.firstName', ''], ['system.fullName', ''],
            ['system.characterDesc', 'Full description'],
            ['system.characterDescPublic', 'What others can see'],
            ['system.characterDescLight', 'Short description'],
            ['system.gender', ''], ['system.asg', 'Age, sex and trade, e.g. "34 year old female baker"'],
            ['system.trade', ''], ['system.race', 'Race text, for non-human races only (needs promptConfig)'],
            ['system.pro', 'he/she'], ['system.capPro', 'He/She'],
            ['system.ppro', 'his/her'], ['system.capPPro', 'His/Her'],
            ['user.firstName', ''], ['user.fullName', ''],
            ['user.characterDesc', 'Full description'],
            ['user.characterDescPublic', 'What others can see'],
            ['user.characterDescLight', 'Short description'],
            ['user.gender', ''], ['user.asg', 'Age, sex and trade'],
            ['user.trade', ''], ['user.race', 'Race text, for non-human races only (needs promptConfig)'],
            ['user.pro', 'he/she'], ['user.capPro', 'He/She'],
            ['user.ppro', 'his/her'], ['user.capPPro', 'His/Her'],
            ['ageGuidance', 'Age-appropriate behaviour guidance for the system character'],
            ['perspective', 'Male/female perspective lines (needs promptConfig)'],
            ['annotateSupplement', 'Currently always empty']
        ]
    },
    {
        group: 'Point of view',
        note: 'Switch between first and second person depending on which prompt is composed.',
        tokens: [
            ['firstSecondName', 'System name (first person) or user name (second person)'],
            ['firstSecondPos', 'my / your'],
            ['firstSecondToBe', 'I am / You are'],
            ['firstSecondWho', 'Who starts, from startMode, e.g. "I\'ll start:"']
        ]
    },
    {
        group: 'Profile comparison',
        tokens: [
            ['profileComparison', 'Relative strength, intelligence, charisma, wisdom, wealth and compatibility'],
            ['profile.ageCompat', ''], ['profile.raceCompat', ''],
            ['profile.romanceCompat', ''], ['profile.leader', 'Who leads, and whether it is contested']
        ]
    },
    {
        group: 'Rating',
        tokens: [
            ['rating', 'Code, e.g. M'], ['ratingName', 'e.g. Mature 17+'],
            ['ratingDesc', 'Short description'], ['ratingRestrict', 'Restriction text'],
            ['ratingMpa', 'MPA equivalent'],
            ['censorWarn', 'System censor warning, AO/RC only (needs promptConfig)'],
            ['assistCensorWarn', 'Assistant censor warning, AO/RC only (needs promptConfig)'],
            ['user.consent', 'Consent line for M/AO/RC and NLP (needs promptConfig)']
        ]
    },
    {
        group: 'Scene, setting and episodes',
        tokens: [
            ['setting', '"The setting is: ..." when setting is set'],
            ['scene', 'Scene lines when includeScene is on (needs promptConfig)'],
            ['scene.auto', 'Scene summary, empty during an episode'],
            ['location.terrain', 'Terrain at the user character\'s location'],
            ['location.terrains', 'Terrain description, when no setting is set'],
            ['episode', 'Episode guidance block'],
            ['episodeAssist', ''], ['episodeReminder', 'Episode stage reminder block'],
            ['episodeRule', 'Episode rule text'], ['episodic', '" episodic" during an episode, else empty'],
            ['interaction.description', 'Description of the current (or a random) interaction']
        ]
    },
    {
        group: 'Rules and NLP',
        tokens: [
            ['dynamicRules', 'Numbered rule list (episode, censor, response, NLP, revision, clarification)'],
            ['nlp', 'System NLP lines when useNLP (needs promptConfig)'],
            ['nlpWarn', 'Assistant NLP lines when useNLP (needs promptConfig)'],
            ['nlp.command', 'The chat config\'s nlpCommand'],
            ['nlpReminder', 'NLP reminder block when useNLP']
        ]
    },
    {
        group: 'Memory',
        note: 'Filled from the memory recalled for the current turn; empty otherwise.',
        tokens: [
            ['memory.context', 'All recalled memory'], ['memory.relationship', ''],
            ['memory.facts', ''], ['memory.decisions', ''], ['memory.emotions', ''],
            ['memory.lastSession', ''], ['memory.count', 'Number of memories recalled']
        ]
    },
    {
        group: 'Citation prompts only',
        note: 'Replaced only in the document-citation user prompt, not in general templates.',
        tokens: [
            ['user.question', 'The user\'s message'],
            ['user.citations', 'Citation references']
        ]
    }
];

/// Keys defined in TemplatePatternEnumType that nothing in Objects7 replaces today. Deliberately
/// omitted from the dialog: they would stay as literal ${...} text in the prompt.
const UNRESOLVED_TOKENS = ['population.animals', 'population.people', 'event.alignment', 'location.name', 'userPrompt'];

const state = { tab: 'conditions', filter: '', copied: null };

function copyChip(t) {
    copyToClipboard(t).then(function (ok) {
        if (!ok) return;
        state.copied = t;
        m.redraw();
        setTimeout(function () { if (state.copied === t) { state.copied = null; m.redraw(); } }, 1200);
    });
}

function matches(parts) {
    let f = state.filter.trim().toLowerCase();
    if (!f) return true;
    return parts.some(function (p) { return p && p.toLowerCase().indexOf(f) > -1; });
}

function codeChip(text) {
    return m('code', {
        class: 'cursor-pointer px-1 rounded bg-gray-100 dark:bg-gray-800 text-blue-700 dark:text-blue-300 hover:bg-blue-100 dark:hover:bg-blue-900/40 whitespace-nowrap',
        title: 'Click to copy',
        onclick: function () { copyChip(text); }
    }, state.copied === text ? 'copied' : text);
}

function th(label) {
    return m('th', { class: 'text-left text-xs font-medium text-gray-500 dark:text-gray-400 py-1 pr-3' }, label);
}

function renderConditions() {
    let rows = CONDITION_FIELDS.concat(CONDITION_VARS).filter(function (r) { return matches(r); });
    return m('div', { 'data-testid': 'pth-conditions' }, [
        m('p', { class: 'text-sm text-gray-600 dark:text-gray-400 mb-2' },
            'A section\'s condition is tested against the chat config when the prompt is composed. If it is false, the section is left out.'),
        m('table', { class: 'w-full text-sm mb-3' }, [
            m('thead', m('tr', [th('Example'), th('Meaning')])),
            m('tbody', CONDITION_SYNTAX.map(function (r) {
                return m('tr', { class: 'border-t border-gray-100 dark:border-gray-800 align-top' }, [
                    m('td', { class: 'py-1 pr-3' }, r[0] === '(empty)' ? m('span', { class: 'italic text-gray-400' }, '(empty)') : codeChip(r[0])),
                    m('td', { class: 'py-1 text-gray-700 dark:text-gray-300' }, r[1])
                ]);
            }))
        ]),
        m('div', { class: 'text-sm font-medium text-gray-700 dark:text-gray-300 mb-1' }, 'Cases where a section is silently left out'),
        m('ul', { class: 'list-disc ml-5 text-sm text-gray-600 dark:text-gray-400 mb-3 space-y-0.5' },
            CONDITION_GOTCHAS.map(function (g) { return m('li', g); })),
        m('div', { class: 'text-sm font-medium text-gray-700 dark:text-gray-300 mb-1' }, 'Chat config fields'),
        m('table', { class: 'w-full text-sm' }, [
            m('thead', m('tr', [th('Field'), th('Type'), th('Notes')])),
            m('tbody', rows.map(function (r) {
                return m('tr', { class: 'border-t border-gray-100 dark:border-gray-800 align-top', 'data-testid': 'pth-field' }, [
                    m('td', { class: 'py-1 pr-3' }, codeChip(r[0])),
                    m('td', { class: 'py-1 pr-3 text-gray-500' }, r[1]),
                    m('td', { class: 'py-1 text-gray-700 dark:text-gray-300' }, r[2])
                ]);
            }))
        ])
    ]);
}

function renderTokens() {
    let groups = TOKEN_GROUPS.map(function (g) {
        let toks = g.tokens.filter(function (t) { return matches([t[0], t[1], g.group]); });
        if (!toks.length) return null;
        return m('div', { class: 'mb-3' }, [
            m('div', { class: 'text-sm font-medium text-gray-700 dark:text-gray-300' }, g.group),
            g.note ? m('div', { class: 'text-xs text-gray-500 dark:text-gray-400 mb-1' }, g.note) : null,
            m('table', { class: 'w-full text-sm' }, m('tbody', toks.map(function (t) {
                return m('tr', { class: 'border-t border-gray-100 dark:border-gray-800 align-top', 'data-testid': 'pth-token' }, [
                    m('td', { class: 'py-1 pr-3 w-1/2' }, codeChip('${' + t[0] + '}')),
                    m('td', { class: 'py-1 text-gray-700 dark:text-gray-300' }, t[1])
                ]);
            })))
        ]);
    });
    return m('div', { 'data-testid': 'pth-tokens' }, [
        m('p', { class: 'text-sm text-gray-600 dark:text-gray-400 mb-2' },
            'Use these in section lines. They are replaced after sections are chosen and ordered. Tokens marked "needs promptConfig" take their text from the chat request\'s prompt config and are empty without one.'),
        groups
    ]);
}

function tabButton(key, label) {
    let active = state.tab === key;
    return m('button', {
        class: 'px-3 py-1.5 text-sm border-b-2 ' + (active
            ? 'border-blue-500 text-blue-600 dark:text-blue-400 font-medium'
            : 'border-transparent text-gray-500 hover:text-gray-700 dark:text-gray-400'),
        'data-testid': 'pth-tab-' + key,
        onclick: function () { state.tab = key; }
    }, label);
}

const helpContent = {
    view: function () {
        return m('div', { class: 'flex flex-col', 'data-testid': 'prompt-template-help' }, [
            m('div', { class: 'flex items-center gap-2 border-b border-gray-200 dark:border-gray-700 mb-2' }, [
                tabButton('conditions', 'Conditions'),
                tabButton('tokens', 'Tokens'),
                m('input', {
                    class: 'ml-auto mb-1 px-2 py-1 text-sm border border-gray-300 dark:border-gray-600 rounded bg-white dark:bg-gray-800',
                    placeholder: 'Filter',
                    'data-testid': 'pth-filter',
                    value: state.filter,
                    oninput: function (e) { state.filter = e.target.value; }
                })
            ]),
            m('div', { class: 'max-h-[60vh] overflow-y-auto pr-1' },
                state.tab === 'tokens' ? renderTokens() : renderConditions())
        ]);
    }
};

/// Open the help dialog on a tab ('conditions' | 'tokens').
function openPromptTemplateHelp(tab) {
    let page = am7model._page;
    if (!page || !page.components || !page.components.dialog) return;
    state.tab = tab === 'tokens' ? 'tokens' : 'conditions';
    state.filter = '';
    state.copied = null;
    page.components.dialog.open({
        title: 'Prompt Template Reference',
        size: 'lg',
        closable: true,
        content: helpContent,
        actions: [{ label: 'Close', icon: 'close', onclick: function () { page.components.dialog.close(); } }]
    });
}

export { openPromptTemplateHelp, CONDITION_SYNTAX, CONDITION_FIELDS, CONDITION_VARS, TOKEN_GROUPS, UNRESOLVED_TOKENS };
