/**
 * Tag cleanup — decides which tags in a membership cloud look like junk.
 *
 * Image auto-taggers and LLM extraction produce a long tail of tags that are function words ("like",
 * "featuring", "of"), caption filler ("image", "depicting"), word fragments ("##ing", "s", "-ish") or
 * phrase fragments ("of the", "woman with"). This module only CLASSIFIES; nothing here deletes anything.
 * The membership cloud shows the candidates pre-ticked for review, and deletion goes through
 * am7client.deleteTags (TagService.deleteTags: PBAC delete + membership cleanup).
 *
 * Pure and dependency-free so it can be unit-tested and reused.
 */

/** English function words: articles, prepositions, conjunctions, pronouns, auxiliaries, determiners. */
const STOPWORDS = new Set([
    'a', 'an', 'the', 'and', 'or', 'but', 'nor', 'so', 'yet', 'if', 'then', 'than', 'as', 'because',
    'of', 'in', 'on', 'at', 'to', 'for', 'from', 'by', 'with', 'without', 'within', 'into', 'onto', 'upon',
    'over', 'under', 'above', 'below', 'between', 'among', 'through', 'across', 'around', 'about', 'against',
    'along', 'behind', 'beside', 'besides', 'beyond', 'near', 'off', 'out', 'up', 'down', 'via', 'per',
    'during', 'while', 'until', 'since', 'before', 'after', 'toward', 'towards', 'like', 'unlike',
    'is', 'are', 'was', 'were', 'be', 'been', 'being', 'am', 'has', 'have', 'had', 'having', 'do', 'does',
    'did', 'doing', 'can', 'could', 'will', 'would', 'shall', 'should', 'may', 'might', 'must',
    'i', 'me', 'my', 'mine', 'we', 'us', 'our', 'ours', 'you', 'your', 'yours', 'he', 'him', 'his', 'she',
    'her', 'hers', 'it', 'its', 'they', 'them', 'their', 'theirs', 'one', 'ones', 'oneself', 'itself',
    'himself', 'herself', 'themselves', 'this', 'that', 'these', 'those', 'there', 'here', 'who', 'whom',
    'whose', 'which', 'what', 'where', 'when', 'why', 'how', 'some', 'any', 'each', 'every', 'either',
    'neither', 'both', 'all', 'few', 'many', 'much', 'more', 'most', 'other', 'another', 'such', 'own',
    'same', 'very', 'too', 'also', 'just', 'only', 'even', 'quite', 'rather', 'really', 'not', 'no', 'yes',
    'etc', 'eg', 'ie', 'vs'
]);

/** Caption / tagger filler: words that describe the picture rather than anything in it. */
const FILLER = new Set([
    'image', 'images', 'photo', 'photos', 'photograph', 'photography', 'picture', 'pictures', 'pic', 'shot',
    'illustration', 'rendering', 'render', 'featuring', 'features', 'featured', 'depicting', 'depicts',
    'depicted', 'showing', 'shows', 'shown', 'show', 'seen', 'appears', 'appearing', 'displayed',
    'displaying', 'containing', 'contains', 'including', 'includes', 'there', 'something', 'thing', 'things',
    'stuff', 'various', 'several', 'other', 'unknown', 'none', 'null', 'undefined', 'n/a', 'na', 'misc'
]);

/**
 * Leading/trailing words that, at the edge of a multi-word tag, mark it as a cut-off phrase ("woman with",
 * "of castles"). Deliberately narrower than STOPWORDS: pronouns and wh-words are excluded so names like
 * "Dr. Who" or "Love Me" survive.
 */
const EDGE_WORDS = new Set([
    'a', 'an', 'the', 'and', 'or', 'but', 'nor', 'as', 'than', 'of', 'in', 'on', 'at', 'to', 'for', 'from',
    'by', 'with', 'without', 'within', 'into', 'onto', 'upon', 'over', 'under', 'between', 'among', 'through',
    'across', 'around', 'about', 'against', 'along', 'behind', 'beside', 'near', 'via', 'per', 'during',
    'while', 'like', 'is', 'are', 'was', 'were', 'be', 'has', 'have', 'had'
]);
function isEdgeWord(w) {
    return EDGE_WORDS.has(w);
}

function normalize(name) {
    return (name == null ? '' : String(name)).trim().toLowerCase().replace(/\s+/g, ' ');
}

/**
 * Why `name` looks like junk, or null when it looks like a real tag.
 * @param {string} name tag name
 * @param {object} [opts]
 * @param {Set<string>|string[]} [opts.extraWords] additional words to treat as junk (lowercase compare)
 * @param {number} [opts.minLength=3] names shorter than this (in letters/digits) are fragments
 * @returns {string|null} a short human-readable reason
 */
function junkReason(name, opts) {
    opts = opts || {};
    let minLength = (typeof opts.minLength === 'number') ? opts.minLength : 3;
    let extra = opts.extraWords instanceof Set ? opts.extraWords : new Set((opts.extraWords || []).map(normalize).filter(Boolean));
    let n = normalize(name);
    if (!n) return 'empty';
    if (extra.has(n)) return 'in your word list';
    if (!/[a-z]/i.test(n)) return /\d/.test(n) ? 'number only' : 'no letters';
    if (n.indexOf('##') > -1) return 'word-piece fragment';
    if (/^[^a-z0-9]|[^a-z0-9.)]$/i.test(n)) return 'starts or ends with punctuation';
    if (/^(.)\1+$/.test(n.replace(/[^a-z]/g, ''))) return 'repeated character';
    let alnum = n.replace(/[^a-z0-9]/g, '');
    if (alnum.length < minLength) return 'too short';
    if (STOPWORDS.has(n)) return 'common word';
    if (FILLER.has(n)) return 'caption filler';
    let words = n.split(/[\s_]+/).filter(Boolean);
    if (words.length > 1) {
        if (words.every(function (w) { return STOPWORDS.has(w) || FILLER.has(w); })) return 'common words only';
        if (isEdgeWord(words[0]) || isEdgeWord(words[words.length - 1])) return 'phrase fragment';
    }
    return null;
}

/**
 * Classify a list of tags.
 * @param {Array<{objectId:string,name:string,type?:string}>} tags
 * @param {object} [opts]
 * @param {Object<string,number>} [opts.counts] objectId → member count; when given, a tag whose count is
 *        absent or 0 is "unused"
 * @param {number} [opts.minCount=0] tags used fewer than this many times are flagged "rarely used" (0 = off)
 * @param {string[]} [opts.extraWords]
 * @param {number} [opts.minLength]
 * @returns {Array<{tag:object, count:number|null, reason:string}>} the junk candidates only, worst first
 *          (fewest members first, then name)
 */
function findJunkTags(tags, opts) {
    opts = opts || {};
    let counts = opts.counts || null;
    let minCount = opts.minCount || 0;
    let extra = new Set((opts.extraWords || []).map(normalize).filter(Boolean));
    let out = [];
    (tags || []).forEach(function (t) {
        if (!t || !t.objectId) return;
        let count = counts ? (counts[t.objectId] || 0) : null;
        let reason = junkReason(t.name, { extraWords: extra, minLength: opts.minLength });
        if (!reason && counts && count === 0) reason = 'unused';
        if (!reason && minCount > 0 && count !== null && count < minCount) reason = 'rarely used (' + count + ')';
        if (reason) out.push({ tag: t, count: count, reason: reason });
    });
    out.sort(function (a, b) {
        let ca = a.count == null ? 0 : a.count, cb = b.count == null ? 0 : b.count;
        if (ca !== cb) return ca - cb;
        return String(a.tag.name || '').localeCompare(String(b.tag.name || ''));
    });
    return out;
}

/** Parse a comma/newline separated word list typed by the user. */
function parseWordList(text) {
    return String(text || '').split(/[,\n]/).map(normalize).filter(Boolean);
}

export { junkReason, findJunkTags, parseWordList, STOPWORDS, FILLER };
