import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';

/**
 * Rebuild-embeddings (vectorize) workflow — opens a dialog to pick chunking options, then calls
 * GET /rest/vector/vectorize/{type}/{objectId}/{chunkType}/{chunkSize}, which REPLACES the object's
 * vector store (VectorUtil.createVectorStore deletes existing chunks first).
 *
 * Why it exists again (2026-12-23): chat context attach only vectorizes an object that has NO vectors
 * yet (ChatService.autoVectorize), so a document edited after it was first attached keeps answering from
 * its old vectors. This is the manual refresh. Defaults match the attach path (WORD / 500).
 *
 * Chunk types are the server's VectorUtil.ChunkEnumType values (SENTENCE, WORD, CHAPTER). The previous
 * list here (PARAGRAPH, SENTENCE, TOKEN, PAGE) offered three values the server does not have.
 *
 * Callable as objectPage.vectorize(entity, inst) or vectorizeObject(type, objectId) directly.
 */

const CHUNK_TYPES = ['WORD', 'SENTENCE', 'CHAPTER'];

async function vectorizeObject(type, objectId, chunkType, chunkSize) {
    return await m.request({
        method: 'GET',
        url: am7client.base() + '/vector/vectorize/' + type + '/' + objectId + '/' + (chunkType || 'WORD').toUpperCase() + '/' + (chunkSize || 500),
        withCredentials: true
    });
}

/** Rebuild with a progress toast and an outcome toast. Returns true on success. */
async function rebuildEmbeddings(type, objectId, chunkType, chunkSize) {
    let tid = page.toast('info', 'Rebuilding embeddings — chunking and embedding content…', -1);
    try {
        let x = await vectorizeObject(type, objectId, chunkType, chunkSize);
        page.dismissToast(tid);
        page.toast(x ? 'success' : 'error', x ? 'Embeddings rebuilt' : 'Embedding rebuild failed — no chunks created (no text content, or not permitted)');
        return !!x;
    } catch (e) {
        page.dismissToast(tid);
        page.toast('error', 'Embedding rebuild failed: ' + (e.message || e));
        return false;
    }
}

async function vectorize(entity, inst) {
    let chunkType = 'WORD';
    let chunk = '500';

    function renderContent() {
        return m('div', { class: 'p-4 space-y-4' }, [
            m('div', { class: 'text-sm text-gray-600 dark:text-gray-300' },
                'Replaces this object\'s embeddings (used by chat attachments and vector search) with fresh ones built from its current content.'),
            m('div', [
                m('label', { class: 'field-label' }, 'Chunk Type'),
                m('select', {
                    class: 'select-field-full',
                    value: chunkType,
                    onchange: function (e) { chunkType = e.target.value; }
                }, CHUNK_TYPES.map(v => m('option', { value: v }, v)))
            ]),
            m('div', [
                m('label', { class: 'field-label' }, 'Chunk Size'),
                m('input', {
                    class: 'text-field-compact',
                    type: 'number',
                    value: chunk,
                    oninput: function (e) { chunk = e.target.value; }
                })
            ])
        ]);
    }

    Dialog.open({
        title: 'Rebuild Embeddings',
        size: 'sm',
        content: { view: renderContent },
        actions: [
            {
                label: 'Cancel', icon: 'cancel',
                onclick: function () { Dialog.close(); }
            },
            {
                label: 'Rebuild', icon: 'check', primary: true,
                onclick: async function () {
                    Dialog.close();
                    await rebuildEmbeddings(inst.model.name, inst.api.objectId(), chunkType, parseInt(chunk, 10) || 500);
                }
            }
        ]
    });
}

export { vectorize, vectorizeObject, rebuildEmbeddings, CHUNK_TYPES };
export default vectorize;
