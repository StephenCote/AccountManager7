/**
 * KI-118: io.query.sort is a list of io.sort {field, order}; sortField/order were removed from io.query.
 * Unit level only: the request body am7client builds and its client-side cache key. The server-side
 * validation (only sortable column-backed fields render, hostile text never reaches SQL) is covered by
 * the Objects7 JUnit TestQuerySort and the Service7 REST test against the live backend.
 */
import { describe, it, expect } from 'vitest';
import { am7client } from '../core/am7client.js';

describe('am7client query sort (KI-118)', () => {
    it('newQuery sends a sort list and no legacy sortField/order', () => {
        const q = am7client.newQuery('data.data');
        expect(Array.isArray(q.entity.sort)).toBe(true);
        expect(q.entity.sort.length).toBe(0);
        expect('sortField' in q.entity).toBe(false);
        expect('order' in q.entity).toBe(false);
        expect(typeof q.order).toBe('undefined');
    });

    it('sort(field, order) replaces the list; addSort appends', () => {
        const q = am7client.newQuery('data.data');
        q.sort('name');
        expect(q.entity.sort).toEqual([{ field: 'name', order: 'ascending' }]);
        q.sort('createdDate', 'descending');
        expect(q.entity.sort).toEqual([{ field: 'createdDate', order: 'descending' }]);
        q.addSort('id', 'descending');
        expect(q.entity.sort).toEqual([
            { field: 'createdDate', order: 'descending' },
            { field: 'id', order: 'descending' }
        ]);
        q.sort(undefined);
        expect(q.entity.sort.length).toBe(2);
    });

    it('random(true) sets randomOrder instead of a magic sort field', () => {
        const q = am7client.newQuery('data.wordNet');
        q.random(true);
        expect(q.entity.randomOrder).toBe(true);
        expect(q.entity.sort.length).toBe(0);
    });

    it('the cache key differs per sort list and is stable for an equal list', () => {
        const mk = (fn) => { const q = am7client.newQuery('data.data'); fn(q); return q.key(); };
        const a = mk(q => { q.sort('description'); q.addSort('name', 'descending'); });
        const b = mk(q => { q.sort('description'); });
        const c = mk(q => { q.sort('description'); q.addSort('name', 'ascending'); });
        const d = mk(q => { q.random(true); });
        const e = mk(() => {});
        const same = mk(q => { q.sort('description'); q.addSort('name', 'descending'); });
        expect(new Set([a, b, c, d, e]).size).toBe(5);
        expect(same).toBe(a);
    });

    it('entry text cannot forge another list\'s cache key (escaped like the server\'s QueryUtil.sortKey)', () => {
        const forged = am7client.newQuery('data.data');
        forged.sort('name:ascending|id', 'descending');
        const real = am7client.newQuery('data.data');
        real.sort('name', 'ascending');
        real.addSort('id', 'descending');
        expect(forged.sortKey()).not.toBe(real.sortKey());
        expect(forged.key()).not.toBe(real.key());
    });
});
