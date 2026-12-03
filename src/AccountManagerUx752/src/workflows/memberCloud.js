import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';
import { findJunkTags, parseWordList } from './tagCleanup.js';

/**
 * Member Cloud workflow — renders tag/membership cloud visualization.
 * Shows tag cloud sized by member count, drill into members with thumbnails.
 *
 * For a data.tag cloud scoped to a group, a "Clean up" view lists tags that look like junk
 * (tagCleanup.js: common words, caption filler, fragments, unused, optionally rarely-used), pre-ticked for
 * review. Deleting removes each tag AND its memberships server-side (am7client.deleteTags).
 */

const CLEANUP_PAGE = 500;
const CLEANUP_MAX = 10000;

/** Every data.tag in group `groupId` (id, objectId, name, type), uncached, paged. */
async function loadGroupTags(groupId) {
    let all = [];
    for (let start = 0; start < CLEANUP_MAX; start += CLEANUP_PAGE) {
        let q = am7client.newQuery('data.tag');
        q.field('groupId', groupId);
        q.entity.request = ['id', 'objectId', 'name', 'type', 'groupId'];
        q.range(start, CLEANUP_PAGE);
        q.sort('name');
        q.cache(false);
        let qr = await page.search(q);
        let rows = (qr && qr.results) ? qr.results : [];
        all = all.concat(rows);
        if (rows.length < CLEANUP_PAGE) break;
    }
    return all;
}

async function memberCloud(modelType, containerId) {
    let stats = await am7client.membershipStats(modelType, 'any', containerId, 200);
    let numericContainer = (typeof containerId === 'number' || /^\d+$/.test(String(containerId || ''))) ? Number(containerId) : 0;
    let canCleanup = modelType === 'data.tag' && numericContainer > 0;
    if ((!stats || !stats.length) && !canCleanup) {
        page.toast('info', 'No membership data found');
        return;
    }
    stats = stats || [];

    let cloudMode = true;
    // Cleanup state (data.tag clouds in a group only).
    let cleanup = null; // { loading, error, tags, counts, candidates, selected:{oid:true}, minCount, wordsText, deleting, result }
    let selectedStat = null;
    let memberList = [];
    let previewSrc = null;
    let searchFilter = '';

    let minCount = Math.min(...stats.map(s => s.count));
    let maxCount = Math.max(...stats.map(s => s.count));

    function getFilteredStats() {
        if (!searchFilter.length) return stats;
        let lf = searchFilter.toLowerCase();
        return stats.filter(s => s.name && s.name.toLowerCase().indexOf(lf) > -1);
    }

    function fontSize(count) {
        if (maxCount === minCount) return 1.5;
        return 0.8 + ((count - minCount) / (maxCount - minCount)) * 2.2;
    }

    function cloudColor(count) {
        let ratio = (maxCount === minCount) ? 0.5 : (count - minCount) / (maxCount - minCount);
        let hue = 210 - (ratio * 160);
        let sat = 55 + (ratio * 25);
        let lit = 92 - (ratio * 20);
        return 'hsl(' + hue + ',' + sat + '%,' + lit + '%)';
    }

    function cloudTextColor(count) {
        let ratio = (maxCount === minCount) ? 0.5 : (count - minCount) / (maxCount - minCount);
        let hue = 210 - (ratio * 160);
        let lit = 35 - (ratio * 10);
        return 'hsl(' + hue + ',60%,' + lit + '%)';
    }

    async function selectStat(stat) {
        selectedStat = stat;
        cloudMode = false;
        memberList = [];
        m.redraw();
        let mems = await am7client.members(modelType, stat.objectId, stat.type || 'any', 0, 100);
        if (mems && mems.length) am7model.updateListModel(mems);
        memberList = mems || [];
        m.redraw();
    }

    function backToCloud() {
        cloudMode = true;
        selectedStat = null;
        memberList = [];
        previewSrc = null;
        cleanup = null;
        m.redraw();
    }

    // ── Cleanup ──────────────────────────────────────────────────────────

    function recomputeCandidates() {
        cleanup.candidates = findJunkTags(cleanup.tags, {
            counts: cleanup.counts,
            minCount: cleanup.minCount,
            extraWords: parseWordList(cleanup.wordsText)
        });
        let sel = {};
        cleanup.candidates.forEach(function (c) { sel[c.tag.objectId] = true; });
        cleanup.selected = sel;
    }

    async function openCleanup() {
        cloudMode = false;
        selectedStat = null;
        cleanup = { loading: true, error: null, tags: [], counts: {}, candidates: [], selected: {}, minCount: 0, wordsText: '', deleting: false, result: null };
        m.redraw();
        try {
            // Unlimited stats (limit 0) so tags past the cloud's top 200 still get a real count.
            am7client.clearCache('data.tag', true);
            let all = await am7client.membershipStats(modelType, 'any', numericContainer, 0);
            let counts = {};
            (all || []).forEach(function (s) { counts[s.objectId] = s.count; });
            cleanup.counts = counts;
            cleanup.tags = await loadGroupTags(numericContainer);
            recomputeCandidates();
        } catch (e) {
            cleanup.error = (e && e.message) || String(e);
        }
        cleanup.loading = false;
        m.redraw();
    }

    function selectedIds() {
        return Object.keys(cleanup.selected).filter(function (k) { return cleanup.selected[k]; });
    }

    async function deleteSelected() {
        let ids = selectedIds();
        if (!ids.length || cleanup.deleting) return;
        let names = cleanup.candidates.filter(function (c) { return cleanup.selected[c.tag.objectId]; })
            .map(function (c) { return c.tag.name; });
        let preview = names.slice(0, 12).join(', ') + (names.length > 12 ? ', … (' + (names.length - 12) + ' more)' : '');
        let ok = await Dialog.confirm({
            title: 'Delete ' + ids.length + ' tag' + (ids.length !== 1 ? 's' : '') + '?',
            message: 'This deletes the tags and removes them from every tagged object. The tagged objects themselves are not touched. ' + preview,
            confirmLabel: 'Delete', confirmIcon: 'delete', destructive: true
        });
        if (!ok) return;
        cleanup.deleting = true;
        m.redraw();
        let res = await am7client.deleteTags(ids);
        cleanup.deleting = false;
        if (!res) {
            page.toast('error', 'Tag cleanup failed');
            m.redraw();
            return;
        }
        cleanup.result = res;
        let gone = {};
        ids.forEach(function (id) { gone[id] = true; });
        (res.failed || []).forEach(function (id) { delete gone[id]; });
        cleanup.tags = cleanup.tags.filter(function (t) { return !gone[t.objectId]; });
        stats = stats.filter(function (s) { return !gone[s.objectId]; });
        recomputeCandidates();
        page.toast(res.failed && res.failed.length ? 'warn' : 'success',
            'Deleted ' + res.deleted + ' tag(s), ' + res.memberships + ' membership(s)' +
            (res.failed && res.failed.length ? '; ' + res.failed.length + ' could not be deleted' : ''));
        m.redraw();
    }

    function renderCleanupView() {
        if (cleanup.loading) return m('div', { style: 'padding:20px;' }, m('em', 'Scanning tags…'));
        if (cleanup.error) return m('div', { style: 'padding:20px;color:#b00;' }, 'Failed to load tags: ' + cleanup.error);
        let nSel = selectedIds().length;
        return m('div', { style: 'display:flex;flex-direction:column;max-height:60vh;', 'data-testid': 'tag-cleanup' }, [
            m('div', { style: 'padding:10px 16px;border-bottom:1px solid #e0e0e0;display:flex;flex-wrap:wrap;gap:12px;align-items:center;' }, [
                m('button', { class: 'am7-dialog-btn am7-dialog-btn-secondary', onclick: backToCloud }, [
                    m('span', { class: 'material-symbols-outlined md-18', style: 'margin-right:4px;' }, 'arrow_back'), 'Back'
                ]),
                m('span', { style: 'color:#666;' }, cleanup.candidates.length + ' of ' + cleanup.tags.length + ' tags look like junk'),
                m('label', { style: 'display:flex;align-items:center;gap:4px;' }, [
                    'Also flag tags used fewer than',
                    m('input', {
                        type: 'number', min: 0, value: cleanup.minCount, class: 'text-field-compact', style: 'width:4em;',
                        'data-testid': 'tag-cleanup-mincount',
                        onchange: function (e) { cleanup.minCount = parseInt(e.target.value) || 0; recomputeCandidates(); }
                    }),
                    'times'
                ]),
                m('input', {
                    type: 'text', placeholder: 'More junk words, comma separated', value: cleanup.wordsText,
                    class: 'text-field-compact', style: 'flex:1;min-width:14em;', 'data-testid': 'tag-cleanup-words',
                    onchange: function (e) { cleanup.wordsText = e.target.value; recomputeCandidates(); }
                })
            ]),
            m('div', { style: 'padding:6px 16px;display:flex;gap:8px;align-items:center;' }, [
                m('button', { class: 'am7-dialog-btn am7-dialog-btn-secondary', onclick: function () { cleanup.candidates.forEach(function (c) { cleanup.selected[c.tag.objectId] = true; }); } }, 'Select all'),
                m('button', { class: 'am7-dialog-btn am7-dialog-btn-secondary', onclick: function () { cleanup.selected = {}; } }, 'Select none'),
                m('span', { style: 'flex:1;' }),
                m('button', {
                    class: 'am7-dialog-btn', disabled: !nSel || cleanup.deleting, 'data-testid': 'tag-cleanup-delete',
                    style: 'background:#c62828;color:#fff;', onclick: deleteSelected
                }, [
                    m('span', { class: 'material-symbols-outlined md-18', style: 'margin-right:4px;' }, 'delete'),
                    cleanup.deleting ? 'Deleting…' : 'Delete selected (' + nSel + ')'
                ])
            ]),
            m('div', { style: 'overflow-y:auto;flex:1;padding:0 16px 12px;' },
                cleanup.candidates.length === 0 ? m('div', { style: 'color:#888;padding:20px;text-align:center;' }, 'No junk tags found.') :
                    m('table', { style: 'width:100%;border-collapse:collapse;' }, [
                        m('thead', m('tr', { style: 'text-align:left;color:#666;font-size:0.85em;' }, [
                            m('th', { style: 'width:2em;' }, ''), m('th', 'Tag'), m('th', 'Members'), m('th', 'Type'), m('th', 'Why')
                        ])),
                        m('tbody', cleanup.candidates.map(function (c) {
                            let oid = c.tag.objectId;
                            return m('tr', { key: oid, style: 'border-top:1px solid #eee;', 'data-testid': 'tag-cleanup-row' }, [
                                m('td', m('input', {
                                    type: 'checkbox', checked: !!cleanup.selected[oid],
                                    onchange: function (e) { cleanup.selected[oid] = e.target.checked; }
                                })),
                                m('td', { style: 'font-weight:500;' }, c.tag.name),
                                m('td', c.count == null ? '–' : c.count),
                                m('td', { style: 'color:#888;font-size:0.85em;' }, (c.tag.type || '').split('.').pop()),
                                m('td', { style: 'color:#666;font-size:0.85em;' }, c.reason)
                            ]);
                        }))
                    ])
            )
        ]);
    }

    function getThumbnailSrc(mem) {
        let memType = mem[am7model.jsonModelKey] || '';
        let orgPath = am7client.dotPath(am7client.currentOrganization);
        if (memType === 'olio.charPerson' && mem.profile && mem.profile.portrait && mem.profile.portrait.contentType) {
            let pp = mem.profile.portrait;
            return am7client.base().replace('/rest', '') + '/thumbnail/' + orgPath + '/data.data' + pp.groupPath + '/' + pp.name;
        }
        if (memType === 'data.data' && mem.contentType && mem.contentType.match(/^image/)) {
            return am7client.base().replace('/rest', '') + '/thumbnail/' + orgPath + '/data.data' + mem.groupPath + '/' + mem.name;
        }
        return null;
    }

    function renderCloudView() {
        let filtered = getFilteredStats();
        return m('div', { style: 'display:flex;flex-direction:column;max-height:60vh;' }, [
            m('div', { style: 'padding:10px 20px;border-bottom:1px solid #e0e0e0;display:flex;gap:10px;align-items:center;' }, [
                m('input', {
                    type: 'text',
                    placeholder: 'Search tags...',
                    value: searchFilter,
                    oninput: function (e) { searchFilter = e.target.value; },
                    class: 'text-field-compact',
                    style: 'flex:1;border-radius:20px;'
                }),
                canCleanup ? m('button', {
                    class: 'am7-dialog-btn am7-dialog-btn-secondary', title: 'Find and delete junk tags',
                    'data-testid': 'tag-cleanup-open', onclick: openCleanup
                }, [m('span', { class: 'material-symbols-outlined md-18', style: 'margin-right:4px;' }, 'cleaning_services'), 'Clean up']) : null
            ]),
            m('div', { style: 'padding:20px;text-align:center;line-height:1.4;overflow-y:auto;flex:1;' },
                filtered.length ? filtered.map(function (stat) {
                    let size = fontSize(stat.count);
                    let bg = cloudColor(stat.count);
                    let fg = cloudTextColor(stat.count);
                    return m('span', {
                        style: 'font-size:' + size + 'em;cursor:pointer;margin:5px 6px;display:inline-block;' +
                            'background:' + bg + ';color:' + fg + ';' +
                            'padding:4px 12px;border-radius:20px;' +
                            'border:1px solid ' + fg + '20;' +
                            'transition:transform 0.15s,box-shadow 0.15s;' +
                            'box-shadow:0 1px 3px rgba(0,0,0,0.08);',
                        title: stat.name + ' (' + stat.count + ')',
                        onmouseenter: function (e) { e.target.style.transform = 'scale(1.08)'; e.target.style.boxShadow = '0 3px 8px rgba(0,0,0,0.15)'; },
                        onmouseleave: function (e) { e.target.style.transform = ''; e.target.style.boxShadow = '0 1px 3px rgba(0,0,0,0.08)'; },
                        onclick: function () { selectStat(stat); }
                    }, [stat.name, m('sup', { style: 'margin-left:3px;font-size:0.65em;opacity:0.7;' }, stat.count)]);
                }) : m('div', { style: 'color:#888;padding:20px;' }, 'No tags match "' + searchFilter + '"')
            )
        ]);
    }

    function renderDetailView() {
        return m('div', { style: 'padding:16px;position:relative;display:flex;flex-direction:column;height:100%;' }, [
            previewSrc ? m('div', {
                style: 'position:absolute;top:0;left:0;right:0;bottom:0;background:rgba(0,0,0,0.85);z-index:10;display:flex;align-items:center;justify-content:center;cursor:pointer;',
                onclick: function () { previewSrc = null; m.redraw(); }
            }, [
                m('img', { src: previewSrc, style: 'max-width:90%;max-height:90%;object-fit:contain;border-radius:4px;box-shadow:0 4px 24px rgba(0,0,0,0.5);' })
            ]) : '',
            m('div', { style: 'margin-bottom:12px;display:flex;align-items:center;gap:16px;' }, [
                m('button', { class: 'am7-dialog-btn am7-dialog-btn-secondary', onclick: backToCloud }, [
                    m('span', { class: 'material-symbols-outlined md-18', style: 'margin-right:4px;' }, 'arrow_back'),
                    'Back'
                ]),
                m('div', [
                    m('h4', { style: 'margin:0 0 4px 0;' }, [
                        m('a', { href: '#!/view/' + modelType + '/' + selectedStat.objectId, target: '_blank' }, selectedStat.name)
                    ]),
                    m('span', { style: 'color:#666;' }, selectedStat.count + ' member' + (selectedStat.count !== 1 ? 's' : ''))
                ])
            ]),
            m('div', { style: 'flex:1;overflow-y:auto;width:100%;' },
                memberList.length === 0 ? m('em', 'Loading members...') :
                    m('div', { style: 'display:grid;grid-template-columns:repeat(auto-fill,minmax(180px,1fr));gap:16px;padding:8px;' },
                        memberList.map(function (mem) {
                            let memType = mem[am7model.jsonModelKey] || 'unknown';
                            let memName = mem.name || mem.objectId;
                            let thumbBase = getThumbnailSrc(mem);
                            let thumb = '';

                            if (thumbBase) {
                                thumb = m('img', {
                                    style: 'width:100%;aspect-ratio:1;border-radius:8px;object-fit:cover;cursor:pointer;',
                                    src: thumbBase + '/256x256',
                                    onerror: function (e) { e.target.style.display = 'none'; },
                                    onclick: function (e) { e.preventDefault(); previewSrc = thumbBase + '/512x512'; m.redraw(); }
                                });
                            } else if (memType === 'olio.charPerson') {
                                thumb = m('div', { style: 'width:100%;aspect-ratio:1;display:flex;align-items:center;justify-content:center;background:#f5f5f5;border-radius:8px;' }, [
                                    m('span', { class: 'material-symbols-outlined', style: 'font-size:64px;color:#999;' }, 'person')
                                ]);
                            }

                            return m('div', {
                                style: 'background:#fafafa;border-radius:12px;padding:12px;box-shadow:0 1px 3px rgba(0,0,0,0.1);transition:box-shadow 0.2s;',
                                onmouseenter: function (e) { e.currentTarget.style.boxShadow = '0 4px 12px rgba(0,0,0,0.15)'; },
                                onmouseleave: function (e) { e.currentTarget.style.boxShadow = '0 1px 3px rgba(0,0,0,0.1)'; }
                            }, [
                                thumb,
                                m('div', { style: 'margin-top:8px;text-align:center;' }, [
                                    m('a', {
                                        href: '#!/view/' + memType + '/' + mem.objectId, target: '_blank',
                                        style: 'font-weight:500;color:#333;text-decoration:none;display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;'
                                    }, memName),
                                    m('span', { style: 'color:#999;font-size:0.75em;' }, memType.split('.').pop())
                                ])
                            ]);
                        })
                    )
            )
        ]);
    }

    Dialog.open({
        title: 'Membership Cloud',
        size: 'xl',
        content: {
            view: function () {
                if (cloudMode) return renderCloudView();
                return cleanup ? renderCleanupView() : renderDetailView();
            }
        },
        actions: [
            {
                label: 'Close', icon: 'close',
                onclick: function () { Dialog.close(); }
            }
        ]
    });
}

export { memberCloud };
export default memberCloud;
