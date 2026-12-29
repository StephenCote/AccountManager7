import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { invalidateStatus } from '../components/contentIndexStatus.js';

/**
 * Rebuild-embeddings (vectorize) REST helpers. The options dialog moved to contentIndex.js (2026-12-28).
 * Calls GET /rest/vector/vectorize/{type}/{objectId}/{chunkType}/{chunkSize}, which REPLACES the object's
 * vector store (VectorUtil.createVectorStore deletes existing chunks first).
 *
 * Why it exists again (2026-12-23): chat context attach only vectorizes an object that has NO vectors
 * yet (ChatService.autoVectorize), so a document edited after it was first attached keeps answering from
 * its old vectors. This is the manual refresh. Defaults match the attach path (WORD / 500).
 *
 * Chunk types are the server's VectorUtil.ChunkEnumType values (SENTENCE, WORD, CHAPTER). The previous
 * list here (PARAGRAPH, SENTENCE, TOKEN, PAGE) offered three values the server does not have.
 *
 * The object/list dialog (contentIndex.js) and the chat ContextPanel call vectorizeObject / rebuildEmbeddings.
 */

const CHUNK_TYPES = ['WORD', 'SENTENCE', 'CHAPTER'];

async function vectorizeObject(type, objectId, chunkType, chunkSize) {
    try {
        return await m.request({
            method: 'GET',
            url: am7client.base() + '/vector/vectorize/' + type + '/' + objectId + '/' + (chunkType || 'WORD').toUpperCase() + '/' + (chunkSize || 500),
            withCredentials: true
        });
    } finally {
        invalidateStatus(type, objectId); // list/object index badges refetch
    }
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

export { vectorizeObject, rebuildEmbeddings, CHUNK_TYPES };
