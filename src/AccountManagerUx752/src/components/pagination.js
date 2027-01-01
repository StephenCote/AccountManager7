import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';

/**
 * The default sort for a list of `type` (UAT 7, 2027-01-01): the model's own `sortField`/`sortOrder` when it
 * declares one (inherited models included, e.g. data.groupExport → generatedDate DESC), else name ASC, else id ASC.
 * Pure apart from reading the model definitions.
 */
function modelSort(type, seen) {
  let mod = am7model.getModel(type);
  if (!mod || (seen = seen || {})[type]) return null;
  seen[type] = true;
  if (mod.sortField && am7model.hasField(type, mod.sortField)) {
    return { sort: mod.sortField, order: String(mod.sortOrder || "ascending").toLowerCase() === "descending" ? "descending" : "ascending" };
  }
  let inh = mod.inherits || [];
  for (let i = 0; i < inh.length; i++) {
    let r = modelSort(inh[i], seen);
    if (r && am7model.hasField(type, r.sort)) return r;
  }
  return null;
}

function defaultSort(type) {
  let s = type ? modelSort(type) : null;
  if (s) return s;
  return { sort: (type && am7model.hasField(type, "name")) ? "name" : "id", order: "ascending" };
}

function newPaginationControl() {
  let requesting = false;
  let embeddedMode = false;
  let infiniteScroll = false;
  let containerCache = {};   // objectId → numeric id cache

  let entity = {
    listFilter: "",
    sort: "name",
    order: "ascending",
    // The type the current sort belongs to. A list of another type (or a fresh mount, resetSort) gets that type's
    // default instead of inheriting whatever the previous list was sorted by (UAT 7).
    sortFor: null,
    // One-shot sort to use instead of the default the next time a type's sort is set (list.js Issue 4: id DESC
    // after returning from /new/ so the new record is on page 1). Consumed once.
    pendingSort: null
  };

  function applySort(s) {
    entity.sort = pages.sort = s.sort;
    entity.order = pages.order = s.order;
  }

  function newPagination(containerType) {
    return {
      navigateByParent: false,
      listSystem: false,
      startRecord: 0,
      recordCount: 10,
      displayCount: 0,
      totalCount: 0,
      counted: false,
      currentPage: -1,
      currentItem: 0,
      pageCount: 0,
      // Issue 4: when true, the next search bypasses the am7client cache (one-shot).
      // Set by list.js when mounting after a /new/ route so stale cached results are not served.
      noCache: false,
      pageResults: [],
      pageState: {},
      resultType: null,
      filter: null,
      containerType: (containerType || "auth.group"),
      containerSubType: null,
      containerId: null,
      container: null,
      sort: entity.sort,
      order: entity.order,
      id: page.uid()
    };
  }

  let pages = newPagination();

  // Client-side sort for lists served from a pre-loaded array (e.g. system roles/permissions/policies,
  // see updatePage()'s pages.listSystem branch) rather than the search API — the server never sees these,
  // so the sort field/order picked in the column header has to be applied here or it's a no-op (KI-7).
  function sortClientList(list, sortField, order) {
    if (!Array.isArray(list) || !sortField) return list;
    let desc = (String(order || "").toLowerCase().indexOf("desc") === 0);
    let out = list.slice();
    out.sort(function (a, b) {
      let av = a ? a[sortField] : undefined;
      let bv = b ? b[sortField] : undefined;
      if (av == null && bv == null) return 0;
      if (av == null) return desc ? 1 : -1;
      if (bv == null) return desc ? -1 : 1;
      if (typeof av === "string" && typeof bv === "string") {
        let c = av.localeCompare(bv);
        return desc ? -c : c;
      }
      if (av < bv) return desc ? 1 : -1;
      if (av > bv) return desc ? -1 : 1;
      return 0;
    });
    return out;
  }

  async function getSearchQuery() {
    if (!pages.resultType) return null;
    // Never build a query for an unknown/unresolved model type (e.g. a "$flex" placeholder or a raw enum
    // that failed to map to a model). Sending it makes the server NPE on ModelSchema.getFields(). Returning
    // null here yields an empty list instead of a bad backend call.
    if (!am7model.getModel(pages.resultType)) {
      console.warn("[pagination] Unknown model type '" + pages.resultType + "' — skipping query (returning empty).");
      return null;
    }
    let q = am7client.newQuery(pages.resultType);
    // Issue 4: bypass cache on fresh mounts (returning from /new/ etc.) so stale results are not served.
    // Explicitly clear the client-side in-memory + SQLite cache for this type so getFromCache()
    // returns a miss, forcing a fresh POST to the server.  Also send cache:false in the request
    // body so the server bypasses its own result cache.
    if (pages.noCache) {
      am7client.clearCache(pages.resultType, true);  // bLocalOnly=true — no server round-trip
      q.entity.cache = false;
    }
    q.entity.request = getRequestFields(pages.resultType);

    if (pages.filter != null) {
      let qf = q.field("name", pages.filter);
      qf.comparator = "like";
    }

    // A sort field the type doesn't have (the server would drop it and sort by nothing) falls back to the type's default.
    if (!pages.sort || !am7model.hasField(pages.resultType, pages.sort)) {
      applySort(defaultSort(pages.resultType));
    }

    q.range(pages.startRecord, pages.recordCount);
    q.sort(pages.sort, pages.order);
    q.field("organizationId", page.user.organizationId);

    if (am7model.hasField(pages.resultType, "tags")) {
      q.entity.request.push("tags");
    }

    let needsContainer = (am7model.isGroup(pages.resultType) && am7model.hasField(pages.resultType, "groupId"))
        || am7model.isParent(pages.resultType);

    if (pages.containerId) {
      let id = containerCache[pages.containerId];
      if (!id) {
        let gq = am7client.newQuery(pages.containerType);
        gq.entity.request = ["id", "objectId", "name", "type"];
        gq.field("objectId", pages.containerId);
        let g = await page.search(gq);
        if (g && g.results && g.results.length) {
          id = g.results[0].id;
          containerCache[pages.containerId] = id;
        }
      }
      if (id) {
        if (am7model.isGroup(pages.resultType) && am7model.hasField(pages.resultType, "groupId")) {
          q.field("groupId", id);
        }
        else if (am7model.isParent(pages.resultType)) {
          q.field("parentId", id);
        }
      }
    } else if (needsContainer) {
      console.warn("[pagination] Type " + pages.resultType + " requires a container but none provided — returning empty results");
      return null;
    }

    return q;
  }

  function handleCount(v) {
    pages.pageResults = [];
    pages.counted = true;
    pages.totalCount = v || 0;

    requesting = false;
    // No m.redraw() here — let the chain complete to handleList() for a single redraw
  }

  function handleList(v) {
    if (v && v[am7model.jsonModelKey] == "io.queryResult") {
      v = v.results;
    }
    // Issue 4: clear the one-shot noCache flag after the first successful list load.
    pages.noCache = false;
    pages.pageResults[pages.currentPage] = v;
    am7model.updateListModel(v);
    requesting = false;
    m.redraw();
  }

  function listRouter(url, iPage) {
    if (embeddedMode) {
      updatePage(iPage);
    }
    else {
      m.route.set(url);
    }
  }

  function navNext(bRedrawOnly) {
    if (pages.currentPage < pages.pageCount) {
      if (bRedrawOnly || embeddedMode) {
        updatePage(pages.currentPage + 1);
      }
      else listRouter(getPageUrl(pages.currentPage + 1), pages.currentPage + 1);
    }
  }

  function navPrev(bRedrawOnly) {
    if (pages.currentPage > 1) {
      if (bRedrawOnly || embeddedMode) {
        updatePage(pages.currentPage - 1);
      }
      else listRouter(getPageUrl(pages.currentPage - 1), pages.currentPage - 1);
    }
  }

  // Infinite scroll: load next page without discarding previous pages
  function loadNextPage() {
    if (requesting) return false;
    if (pages.currentPage >= pages.pageCount) return false;
    updatePage(pages.currentPage + 1);
    return true;
  }

  // Infinite scroll: concatenate all loaded pages from 1..currentPage
  function allResults() {
    let out = [];
    for (let i = 1; i <= pages.currentPage; i++) {
      if (pages.pageResults[i]) out = out.concat(pages.pageResults[i]);
    }
    return out;
  }

  function hasMorePages() {
    return pages.currentPage < pages.pageCount;
  }

  function updatePage(iPage) {
    if (requesting) return;
    if (!pages.resultType) return;
    if (iPage <= 0 || iPage > pages.pageCount) {
      return;
    }

    pages.currentPage = iPage;
    pages.startRecord = (iPage - 1) * pages.recordCount;
    pages.currentItem = -1;

    if (pages.pageResults[iPage]) {
      m.redraw();
    }
    else {
      /// filter is used for count and list through the search API, which allows for scoping to the current group and recurse through child group structures
      ///
      requesting = true;
      let reqPages = pages;

      if (pages.containerSubType != null && pages.containerSubType.match(/^(user|account|person|bucket)$/gi)) {
        am7client.members(pages.containerType, pages.containerId, pages.resultType, pages.startRecord, pages.recordCount, function (v) {
          if (reqPages !== pages) return;
          handleList(v);
        });
      }
      else if (pages.listSystem && pages.resultType.match(/^(policy\.policy|auth\.role|auth\.permission)$/gi)) {
        let ttype = pages.resultType.substring(pages.resultType.lastIndexOf(".") + 1, pages.resultType.length);
        let uType = ttype.substring(0, 1).toUpperCase() + ttype.slice(1);
        let fType = uType + "s";
        if (uType.match(/y$/)) fType = uType.slice(0, uType.length - 1) + "ies";
        let v;
        if ((v = page.application["system" + fType])) {
          let sorted = sortClientList(v, pages.sort, pages.order);
          let i = parseInt(pages.startRecord);
          let c = parseInt(pages.recordCount);
          let modList = sorted.slice(i, i + c);
          handleList(modList);
        }
      }
      else if (pages.resultType.match(/^request$/)) {
        console.warn("REFACTOR LIST REQUESTS");
      }
      else {
        getSearchQuery().then((q) => {
          if (reqPages !== pages) return;
          if (!q) { requesting = false; handleList([]); return; }
          am7client.search(q, function (v) {
            if (reqPages !== pages) return;
            handleList(v);
          });
        });
      }
    }
  }

  let _columnProvider = null;

  function getRequestFields(type) {
    let flds = am7model.queryFields(type);
    /// Pull additional fields from the decorator's type-specific header map
    let dec = page.components.decorator;
    let decoratorFields = (dec && typeof dec.getHeaders === 'function')
      ? dec.getHeaders(type)
      : (dec && typeof dec.map === 'function' ? dec.map() : []);
    decoratorFields.forEach(field => {
      if (!field.match(/^_/) && !flds.includes(field) && am7model.hasField(type, field)) {
        flds.push(field);
      }
    });
    // Include custom columns from list view column picker
    if (_columnProvider) {
      let extraCols = _columnProvider(type);
      if (extraCols) {
        extraCols.forEach(col => {
          if (!flds.includes(col) && am7model.hasField(type, col)) {
            flds.push(col);
          }
        });
      }
    }
    return flds;
  }

  function stopPaginating() {
    pagination.paginating = false;
    // Reset `requesting` too, not just `pages` — otherwise an in-flight async fetch (e.g. the
    // container-lookup promise in updateList()) that resolves AFTER this reset takes its
    // "stale, discard" branch (reqPages !== pages) without ever clearing `requesting`, and every
    // future pagination.update() call permanently no-ops at its `if (requesting) return;` guard
    // until something else happens to call pagination.new() again. This is exactly what left the
    // list view empty after toggling container/group-nav mode back off (KI-9): the route change
    // unmounts the old list vnode (onremove -> stopPaginating) while a container-lookup fetch
    // kicked off just beforehand is still in flight; toggleGrid's icon-view path never hit this
    // because it re-queries synchronously without an intervening route change/unmount.
    requesting = false;
    pages = newPagination();
    containerCache = {};
  }

  function updateList(type, containerId, navigateByParent, filter, startRecord, recordCount, bSystem) {
    if (requesting) return;
    pagination.paginating = true;

    entity.listFilter = filter || "";
    if (entity.sortFor !== type) {
      applySort(entity.pendingSort || defaultSort(type));
      entity.pendingSort = null;
      entity.sortFor = type;
    }
    let sortChange = (entity.sort != pages.sort || entity.order != pages.order);

    if (
      sortChange
      ||
      ((pages.filter == null && entity.listFilter.length) || (pages.filter != null && pages.filter != entity.listFilter))
      ||
      (pages.containerId != null && pages.containerId != containerId)
      ||
      (!isNaN(recordCount) && recordCount > 0 && pages.recordCount != recordCount)
    ) {
      /// TODO: Need to clean all of this up - the pagination state object needs a better relationship with the entity containing the filter and any search/query configuration
      /// A lot of this is due to the original API being driven by listing by type and membership, and it's morphed into the query/search format which is more flexible (albeit still somewhat limited by type)
      ///
      let sort = pages.sort;
      let order = pages.order;
      pages = newPagination();
      entity.sort = sort;
      entity.order = order;
      pages.sort = sort;
      pages.order = order;
      pages.recordCount = (!isNaN(recordCount) && recordCount > 0 ? recordCount : pages.recordCount);
      pages.filter = (entity.listFilter.length ? entity.listFilter : null);
    }

    pages.navigateByParent = navigateByParent;
    pages.listSystem = bSystem;
    if (type.match(/^(system\.user|auth\.permission|auth\.role|auth\.request|auth\.control)$/gi) || navigateByParent) pages.containerType = type;
    pages.resultType = type;
    pages.containerId = containerId;

    /// Need to get the container to understand the subType, such as GROUP/DATA vs GROUP/BUCKET
    if (containerId && pages.container == null) {
      requesting = true;
      let reqPages = pages;
      new Promise(function(resolve) {
        am7client.get(pages.containerType, pages.containerId, function(v) { resolve(v); });
      }).then(v => {
        /// If a newer navigation replaced the pagination state while this container
        /// load was in flight (e.g. switching the picker source from Home to Favorites
        /// before the first load settled), this response is stale. Discard it so it
        /// does not stamp the wrong container/subType onto the current state — which
        /// would, for a bucket like Favorites, fall through to the groupId-child count
        /// (0 members) and render blank.
        if (reqPages !== pages) return;
        requesting = false;
        if (v != null) {
          pages.container = v;
          containerCache[pages.containerId] = v.id;
          if (pages.containerType.match(/^auth\.group$/gi)) {
            pages.containerSubType = pages.container.type;
          }
          // Chain into count step immediately
          doCount(type, bSystem, startRecord, recordCount);
        }
        else {
          // Mark as failed so we don't retry infinitely
          pages.container = false;
          pages.counted = true;
          pages.totalCount = 0;
          pages.pageCount = 0;
          console.error("Error loading container: " + pages.containerType + " / " + pages.containerId);
          m.redraw();
        }
      });
    }
    else if (!pages.counted) {
      doCount(type, bSystem, startRecord, recordCount);
    }
    else {
      doSearchPage(startRecord, recordCount);
    }
  }

  function doCount(type, bSystem, startRecord, recordCount) {
    if (requesting) return;
    requesting = true;
    let reqPages = pages;
    if (pages.containerSubType != null && pages.containerSubType.match(/^(system\.user|identity\.account|identity\.person|bucket)$/gi)) {
      am7client.countMembers(pages.containerType, pages.containerId, type, function (v) {
        if (reqPages !== pages) return;
        handleCount(v);
        doSearchPage(startRecord, recordCount);
      });
    }
    else if (bSystem && type.match(/^(policy\.policy|auth\.role|auth\.permission)$/gi)) {
      let ttype = type.substring(type.lastIndexOf(".") + 1, type.length);
      let uType = ttype.substring(0, 1).toUpperCase() + ttype.slice(1);
      let fType = uType + "s";
      if (uType.match(/y$/)) fType = uType.slice(0, uType.length - 1) + "ies";
      if (page.application["system" + fType]) {
        handleCount(page.application["system" + fType].length);
        doSearchPage(startRecord, recordCount);
      }
    }
    else if (type.match(/^request$/gi)) {
      console.warn("REFACTOR COUNT REQUESTS");
    }
    else {
      getSearchQuery().then((req) => {
        if (reqPages !== pages) return;
        if (!req) { requesting = false; handleCount(0); m.redraw(); return; }
        req.recordCount = 0;
        page.count(req).then((v) => {
          if (reqPages !== pages) return;
          handleCount(v);
          doSearchPage(startRecord, recordCount);
        });
      });
    }
  }

  function doSearchPage(startRecord, recordCount) {
    if (pages.totalCount > 0) pages.pageCount = Math.ceil(pages.totalCount / pages.recordCount);
    if (isNaN(startRecord)) startRecord = 0;
    if (isNaN(recordCount)) recordCount = pages.recordCount;
    pages.startRecord = startRecord;
    pages.recordCount = recordCount;

    let usePage = 0;
    if (recordCount > 0) {
      usePage = 1;
      if (startRecord > 1) usePage = Math.ceil(startRecord / pages.recordCount) + 1;
      if (usePage != pages.currentPage) {
        updatePage(usePage);
      }
    }
  }

  function doFilter(sFilt, bRedrawOnly) {
    let url = page.getRawUrl() + "?startRecord=0";
    pages = newPagination();
    entity.listFilter = sFilt || "";
    console.log("Filter: ", entity);
    if (entity.listFilter != null && entity.listFilter.length) {
      url += "&filter=" + encodeURI(entity.listFilter);
      pages.filter = entity.listFilter;
    }
    if (bRedrawOnly) {
      m.redraw();
    }
    else {
      listRouter(url);
    }
  }

  function getPageUrl(iPage, iCount) {
    if (isNaN(iPage)) iPage = pages.currentPage;
    if (isNaN(iCount)) iCount = pages.recordCount;
    let url = page.getRawUrl();
    let filter = "";
    if (pages.filter != null) filter = "&filter=" + encodeURI(pages.filter);
    url += "?startRecord=" + ((iPage - 1) * iCount) + filter + "&recordCount=" + iCount;
    let stem = (typeof page.uriStem === 'function') ? page.uriStem() : "";

    return url + (stem.length ? "&" + stem : "");
  }

  function paginationControlBar() {
    return m("div", { class: "result-nav-outer" }, [
      m("div", { class: "result-nav-inner" }, [
        m("div", { class: "count-label" }, "Showing " + pages.currentPage + " of " + pages.pageCount + " (" + pages.totalCount + ")"),
        m("nav", { class: "result-nav" }, [
          pageButtons()
        ])
      ])
    ]);
  }

  function pageButtons(bRedrawOnly) {
    let btns = [];

    btns.push(paginationButton("previous button", "keyboard_double_arrow_left", "", function () { listRouter(getPageUrl(1), 1); }));
    btns.push(paginationButton("button", "chevron_left", "", function () { navPrev(); }));

    let bMore = (pages.pageCount > 7);
    let left = pages.currentPage - 3;

    if (left < 1) left = 1;

    let right = pages.currentPage + 3;
    if (right < 7) right = 7;
    right = Math.min(pages.pageCount, right);

    if (pages.currentPage > 3 && (right - left) < 7) {
      left = Math.max(right - 6, 1);
    }

    let maxI = Math.max(right, 7);
    for (let i = left; i <= maxI; i++) {
      let style = "page";
      let fHandler;
      if (i > pages.pageCount) {
        btns.push(paginationButton("page", null, ""));
        continue;
      }
      if (pages.currentPage == i) style = "page-current";
      else fHandler = function () {
        listRouter(getPageUrl(i), i);
      };
      btns.push(paginationButton(style, null, i, fHandler));
    }

    btns.push(paginationButton("button", "chevron_right", "", function () { navNext(); }));
    btns.push(paginationButton("next button", "keyboard_double_arrow_right", "", function () { listRouter(getPageUrl(pages.pageCount), pages.pageCount); }));

    return btns;
  }

  function getPageState(o) {
    if (!pages.pageState[o.objectId]) {
      pages.pageState[o.objectId] = { checked: false };
    }
    return pages.pageState[o.objectId];
  }

  function paginationButton(sClass, sIco, sLabel, fHandler) {
    return page.iconButton(sClass, sIco, sLabel, fHandler);
  }

  let pagination = {
    requesting: requesting,
    entity: entity,
    paginating: false,
    new: function () {
      requesting = false;
      pages = newPagination();
      return pages;
    },
    pages: function () { return pages; },
    /** Forget the current sort so the next list load uses its type's default (call on a fresh list mount). */
    resetSort: function () { entity.sortFor = null; entity.pendingSort = null; },
    /** Use this sort, once, instead of the type default on the next load (after resetSort). */
    overrideSort: function (field, order) { entity.sortFor = null; entity.pendingSort = { sort: field, order: order || "ascending" }; },
    pageBarView: paginationControlBar,
    update: updateList,
    searchQuery: getSearchQuery,
    handleCount: handleCount,
    handleList: handleList,
    next: navNext,
    prev: navPrev,
    filter: doFilter,
    url: getPageUrl,
    pageButtons: pageButtons,
    state: getPageState,
    button: paginationButton,
    stop: stopPaginating,
    setEmbeddedMode: function (bEmbed) { embeddedMode = bEmbed; },
    setInfiniteScroll: function (b) { infiniteScroll = b; },
    isInfiniteScroll: function () { return infiniteScroll; },
    // True when the user changed sort/order but it hasn't been applied (re-queried) yet. Lets the list's
    // update() proceed past its embedded/picker early-return so sorting works in the popup picker too.
    sortPending: function () { return (entity.sort !== pages.sort || entity.order !== pages.order); },
    // Re-run the current list with the current sort/order (updateList detects the sortChange, clears the page
    // cache + re-queries). Used by the column-sort click so sorting works in contexts without an onupdate
    // re-query cycle (e.g. the embedded popup picker, which renders via renderContent, not a mounted component).
    resort: function () { return updateList(pages.resultType, pages.containerId, pages.navigateByParent, pages.filter, 0, pages.recordCount, pages.listSystem); },
    allResults: allResults,
    loadNextPage: loadNextPage,
    hasMorePages: hasMorePages,
    setColumnProvider: function (fn) { _columnProvider = fn; }
  };

  return pagination;
}

export { newPaginationControl, defaultSort };
export default newPaginationControl;
