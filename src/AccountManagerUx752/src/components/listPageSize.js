/**
 * List page size (UAT 6, 2027-01-01): rows per page in the table list view, picked from the list toolbar and
 * remembered in localStorage ("am7.listPageSize", the am7.* convention of am7.theme / am7.density / am7.breadcrumb).
 * The grid (icon) view keeps its own fixed count with infinite scroll; this applies to the table view only.
 * A recordCount in the route (?recordCount=) still wins for that page, so shared / bookmarked URLs keep their size.
 */
export const PAGE_SIZE_KEY = 'am7.listPageSize';
export const PAGE_SIZES = [10, 25, 50, 100];
export const DEFAULT_PAGE_SIZE = 10;

function storage() {
    try { return (typeof localStorage !== 'undefined') ? localStorage : null; } catch (e) { return null; }
}

/** A size from PAGE_SIZES, or null. Pure. */
export function normalizePageSize(v) {
    let n = parseInt(v, 10);
    return PAGE_SIZES.indexOf(n) > -1 ? n : null;
}

/** The saved page size, or DEFAULT_PAGE_SIZE. */
export function getListPageSize() {
    let st = storage();
    let v = null;
    try { v = st ? normalizePageSize(st.getItem(PAGE_SIZE_KEY)) : null; } catch (e) { v = null; }
    return v || DEFAULT_PAGE_SIZE;
}

/** Save a page size; returns the size saved, or null when it is not one of PAGE_SIZES. */
export function setListPageSize(v) {
    let n = normalizePageSize(v);
    if (!n) return null;
    let st = storage();
    try { if (st) st.setItem(PAGE_SIZE_KEY, String(n)); } catch (e) { /* storage unavailable: session-only */ }
    return n;
}
