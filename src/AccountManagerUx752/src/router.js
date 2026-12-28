import m from 'mithril';
import { am7client } from './core/am7client.js';
import { am7model } from './core/model.js';
import { page } from './core/pageClient.js';
import { initFeatures, loadFeatureRoutes } from './features.js';
import { disabledFeatureRouteKey, createDisabledFeatureRoute } from './core/featureRoute.js';
import { resolveFeatureProfile } from './core/featureProfile.js';
import { applySdModelLimits } from './core/formDef.js';

// Import views
import sigView from './views/sig.js';
import setupView from './views/setup.js';
import { resolveUnauthenticatedRoute } from './core/setupSupport.js';
import { panel } from './components/panel.js';
import { navigation, navigable } from './components/navigation.js';
import { newListControl } from './views/list.js';
import { newObjectPage } from './views/object.js';
import { newNavigatorControl } from './views/navigator.js';
import { newExplorerControl } from './views/explorer.js';
import { appPanelView } from './views/appPanel.js';
import { am7decorator } from './components/decorator.js';
import { newPaginationControl } from './components/pagination.js';
import { initTheme, menuVersion } from './components/topMenu.js';
import { startPolling, stopPolling } from './components/notifications.js';
import { contextMenuComponent } from './components/contextMenu.js';
import { ObjectPicker } from './components/picker.js';
import { serviceStatusBanner } from './components/serviceStatusBanner.js';
import { IndexRunDock } from './workflows/indexRuns.js';
import './components/breadcrumb.js'; // registers page.components.breadCrumb

// --- Performance: guard components skip re-render when state unchanged ---

let _navRoute = null;

let _navHide = undefined;

let _navCrumbVisible = undefined;

let _navCrumbVersion = undefined;

let _navMenuVersion = undefined;

const NavGuard = {
    onbeforeupdate(vnode) {
        let route = m.route.get();
        let hide = vnode.attrs.hideBreadcrumb;
        // The breadcrumb bar renders inside the nav subtree, so its toggle (App Panel) and its
        // async group-context fetches (which complete after the route has settled) must get through the guard.
        let crumb = page.components.breadCrumb;
        let crumbVisible = crumb ? crumb.isVisible() : undefined;
        let crumbVersion = crumb ? crumb.contextVersion() : undefined;
        // The top menu is in the nav subtree too: its emoji picker opens/closes/browses without a route change.
        let menuVer = menuVersion();
        if (route === _navRoute && hide === _navHide && crumbVisible === _navCrumbVisible
            && crumbVersion === _navCrumbVersion && menuVer === _navMenuVersion) return false;
        _navRoute = route;
        _navHide = hide;
        _navCrumbVisible = crumbVisible;
        _navCrumbVersion = crumbVersion;
        _navMenuVersion = menuVer;
        return true;
    },
    view(vnode) {
        return m(navigation, vnode.attrs);
    }
};

const OverlayGuard = {
    view() {
        return [
            m(contextMenuComponent),
            page.authenticated() ? m(serviceStatusBanner.component) : null,
            // Content-index runs (Embeddings, Summary & PageIndex) after their dialog closes: non-modal, every page.
            page.authenticated() ? m(IndexRunDock) : null,
            page.loadToast(),
            page.components.dialog.loadDialogs()
        ];
    }
};

// Wire components onto page for cross-module access
page.components.panel = panel;
page.components.navigation = navigation;
page.components.decorator = am7decorator;
page.navigable = navigable();
page.navigable.init();
page.pagination = newPaginationControl;

// Initialize theme from localStorage
initTheme();

// Create shared list and object page instances
let listControl = newListControl();
let objectPageControl = newObjectPage();
page.objectPage = objectPageControl;
/// The top menu's quick chat reads the list's checked rows through this (chat/quickChat.js).
page.components.listView = listControl;
let navigatorControl = newNavigatorControl();
let explorerControl = newExplorerControl();

// Layout wrapper that renders overlays via guarded component
function layout(content) {
    return [
        content,
        m(OverlayGuard)
    ];
}

// Shared page layout: nav (guarded) + scrollable content area
function pageLayout(innerContent, navAttrs) {
    return m("div", { class: "app-shell" }, [
        m(NavGuard, navAttrs || {}),
        m("main", { class: "flex-1 overflow-auto flex bg-white dark:bg-gray-900", role: "main" }, [
            innerContent
        ]),
        m(ObjectPicker.PickerView)
    ]);
}

const routes = {
    "/sig": {
        view: function () {
            return layout(m(sigView));
        }
    },
    /// First-run setup MUST be a core route: refreshApplication() only mounts the core `routes`
    /// object when unauthenticated (lazy feature routes load after login), so a feature route
    /// would be unreachable here. The view itself re-probes /rest/setup/state and redirects to
    /// /sig when setup is already initialized or unavailable.
    "/setup": {
        view: function () {
            return layout(m(setupView));
        }
    },
    "/main": {
        view: function () {
            if (!page.authenticated()) return layout(m("div", "Not authenticated"));
            return layout(pageLayout(m(panel), { hideBreadcrumb: true }));
        }
    },
    "/list/:type": {
        oninit: function (v) { listControl.view.oninit(v); },
        oncreate: function (v) { listControl.view.oncreate(v); },
        onupdate: function (v) { listControl.view.onupdate(v); },
        onremove: function () { listControl.view.onremove(); },
        view: function (vnode) {
            return layout(pageLayout(listControl.renderContent(vnode)));
        }
    },
    "/list/:type/:objectId": {
        oninit: function (v) { listControl.view.oninit(v); },
        oncreate: function (v) { listControl.view.oncreate(v); },
        onupdate: function (v) { listControl.view.onupdate(v); },
        onremove: function () { listControl.view.onremove(); },
        view: function (vnode) {
            return layout(pageLayout(listControl.renderContent(vnode)));
        }
    },
    "/plist/:type/:objectId": {
        oninit: function (v) { v.attrs.navigateByParent = true; listControl.view.oninit(v); },
        oncreate: function (v) { listControl.view.oncreate(v); },
        onupdate: function (v) { listControl.view.onupdate(v); },
        onremove: function () { listControl.view.onremove(); },
        view: function (vnode) {
            return layout(pageLayout(listControl.renderContent(vnode)));
        }
    },
    "/view/:type/:objectId": {
        oninit: function (v) { objectPageControl.view.oninit(v); },
        oncreate: function (v) { if (objectPageControl.view.oncreate) objectPageControl.view.oncreate(v); },
        /// Same route, different :objectId (a picker View button, a link, a typed URL) reuses this component, so oninit
        /// does not run again. objectPage's onbeforeupdate detects the new objectId and reloads; without this passthrough
        /// the page kept showing - and Save kept writing - the previous object (found 2026-12-28: Detect from Model on
        /// config A, then opening config B, showed A and would have saved A). Returns undefined, so the redraw proceeds.
        onbeforeupdate: function (v) { objectPageControl.view.onbeforeupdate(v); },
        onremove: function () { objectPageControl.view.onremove(); },
        view: function (vnode) {
            try {
                return layout(pageLayout(objectPageControl.renderContent(vnode)));
            } catch (e) {
                console.error('[router] view error', e);
                return layout(pageLayout(m("div", { style: "color:red;padding:20px" }, "Error: " + e.message)));
            }
        }
    },
    "/nav": {
        oninit: function(v) { navigatorControl.view.oninit(v); },
        onremove: function() { if (navigatorControl.view.onremove) navigatorControl.view.onremove(); },
        view: function(vnode) {
            return layout(pageLayout(navigatorControl.renderContent()));
        }
    },
    "/explorer": {
        oninit: function(v) { explorerControl.view.oninit(v); },
        onremove: function() { if (explorerControl.view.onremove) explorerControl.view.onremove(); },
        view: function() {
            return layout(pageLayout(explorerControl.renderContent()));
        }
    },
    "/app": {
        view: function() {
            return layout(pageLayout(m(appPanelView)));
        }
    },
    "/new/:type": newObjectRoute(false),
    "/new/:type/:objectId": newObjectRoute(false),
    "/pnew/:type/:objectId": newObjectRoute(true)
};

function newObjectRoute(byParent) {
    return {
        oninit: function (v) { v.attrs.new = true; if (byParent) v.attrs.parentNew = true; objectPageControl.view.oninit(v); },
        oncreate: function (v) { if (objectPageControl.view.oncreate) objectPageControl.view.oncreate(v); },
        onremove: function () { objectPageControl.view.onremove(); },
        view: function (vnode) {
            try {
                return layout(pageLayout(objectPageControl.renderContent(vnode)));
            } catch (e) {
                console.error('[router] new error', e);
                return layout(pageLayout(m("div", { style: "color:red;padding:20px" }, "Error: " + e.message)));
            }
        }
    };
}

/// §3.6 — disabled deep-link feedback. A path owned by a known-but-disabled feature used to fall
/// through to the "/main" default with no explanation. The resolver lives in core/featureRoute.js
/// (see the mechanism note there); only the layout wrapper is supplied from here.
const disabledFeatureRoute = createDisabledFeatureRoute({
    wrap: function (content) { return layout(pageLayout(content)); }
});

function init() {
    window.addEventListener("beforeunload", takeDown);
    // Mithril v2 listens for popstate, not hashchange. Bridge external hash
    // changes (e.g. Playwright page.goto, browser address bar edits) so the
    // router picks them up.
    window.addEventListener('hashchange', function() {
        try {
            let hash = window.location.hash;
            if (hash.startsWith('#!')) {
                let route = hash.slice(2);
                if (m.route.get() !== route) {
                    m.route.set(route);
                }
            }
        } catch(e) { /* router not yet initialised */ }
    });
    refreshApplication();
}

function takeDown() {
    if (page.wss) {
        page.wss.close();
    }
}

async function refreshApplication() {
    let usr = await am7client.principal();
    let rt = window.location.hash.slice(window.location.hash.indexOf("/"));
    // Restore saved return route from 401 redirect — only when authenticated
    if (usr != null) {
        let returnRoute = sessionStorage.getItem("am7.returnRoute");
        if (returnRoute) {
            sessionStorage.removeItem("am7.returnRoute");
            rt = returnRoute;
        }
    }
    page.application = undefined;
    page.user = usr;

    // Feature profile precedence (§3.7): ?features= -> server org config -> __FEATURE_PROFILE__ -> 'standard'.
    // Previously the server was tried first and its default was "everything", so ?features= and the
    // build define were dead for any logged-in user.
    //
    // The resolution itself lives in core/featureProfile.js so it is unit-testable — router.js cannot
    // be imported by a test (it eagerly builds the view graph), and the failure branch below is
    // exactly the kind of thing that must not be "covered" by grepping this file's source text.
    let resolved = await resolveFeatureProfile({
        devMode: page.devMode,
        search: (typeof window !== 'undefined' && window.location ? window.location.search : ''),
        user: usr,
        getFeatureConfig: () => am7client.getFeatureConfig(),
        buildProfile: (typeof __FEATURE_PROFILE__ !== 'undefined' ? __FEATURE_PROFILE__ : null)
    });
    initFeatures(resolved.profile);
    // NOTE: the visible notice for resolved.configFailed is raised further down, AFTER the router is
    // mounted — a toast raised here would have nothing to render into.
    let configFailed = resolved.configFailed;

    if (usr == null) {
        page.wss.close();
        stopPolling();
        serviceStatusBanner.stop();
        /// Unauthenticated: decide between the first-run setup page and sign-in. The
        /// /rest/setup/state probe is gated to this path and its "setup not needed" answer is
        /// cached in sessionStorage, so it is not a round trip on every login-page hit.
        rt = await resolveUnauthenticatedRoute(
            () => am7client.setupState(),
            (typeof sessionStorage !== "undefined" ? sessionStorage : null)
        );
        m.route(document.body, rt, routes);
        if (rt === "/setup" && m.route.get() !== "/setup") {
            /// A stale hash (e.g. #!/sig from a prior visit) wins over the default route in
            /// Mithril, so force the setup route when the server says it is uninitialized.
            m.route.set(rt);
        }
    } else {
        am7client.currentOrganization = usr.organizationPath;
        let app = await am7client.application();
        page.application = app;
        if (app && app != null) {
            if (am7model.updateListModel) {
                for (let v in app) {
                    if (app[v] instanceof Array) {
                        am7model.updateListModel(app[v], am7model.getModelField(app.schema, v));
                    }
                }
            }
            setContextRoles(app);
            if (!rt.length || rt == "/sig") rt = "/main";
            page.wss.connect();
            startPolling();
            refreshSdModelLimits();
            // Degraded-services banner (ServiceStatusDesign §8): fire-and-forget, fails silently, never forceLogin.
            serviceStatusBanner.start();
        } else {
            rt = "/sig";
        }

        // Load lazy feature routes and merge with core routes, then the disabled-feature catch-all
        // (registered last so core/feature routes still resolve synchronously — see §3.6 note above).
        let featureRoutes = await loadFeatureRoutes();
        let allRoutes = Object.assign({}, routes, featureRoutes);
        allRoutes[disabledFeatureRouteKey] = disabledFeatureRoute;

        // Initialize Mithril router with all routes (core + feature).
        // Always explicitly navigate to the desired route after mounting, because
        // if the current URL hash matches a route (e.g. #!/sig from a prior unauthenticated
        // visit), Mithril will route there instead of using the default route.
        m.route(document.body, "/main", allRoutes);
        m.route.set(rt);

        if (configFailed) {
            // Visible notice, per the §3.7 implementation note — a silent fail-open to "everything"
            // is how nobody notices the feature config is broken.
            page.toast('warn', 'Feature configuration could not be read — all features enabled for this session.');
        }
    }

    page.router = {
        refresh: refreshApplication,
        routes,
        route: function (path) {
            m.route.set(path);
        }
    };
}

/**
 * Fill the generic SD form dropdowns with the checkpoints the SD server actually has.
 *
 * Called from the AUTHENTICATED branch of refreshApplication, which is the earliest point both
 * preconditions hold: there is a session (the endpoint is authenticated) and the forms are
 * registered. formDef.js used to attempt this at module scope and it never ran once — see
 * applySdModelLimits' own note for why.
 *
 * The SD module is imported dynamically so this does not pull sdConfig.js into the boot bundle;
 * features/media.js and features/chat.js already load it the same way. fetchModels memoizes, so if
 * one of those got there first this is free.
 *
 * Fire-and-forget and fully non-fatal: an unreachable SD server must not stop the application from
 * routing. The dropdowns then fall back to the empty list, which core/view.js already tolerates.
 */
function refreshSdModelLimits() {
    import('./components/sdConfig.js')
        .then(function (mod) {
            let sd = mod && mod.am7sd;
            return (sd && sd.fetchModels) ? sd.fetchModels() : null;
        })
        .then(function (models) {
            if (!models || !models.length) return;
            let updated = applySdModelLimits(models);
            if (!updated) {
                /// Zero means no form or model field matched - the names moved. Worth a warning:
                /// the silent version of this is exactly how the old block went unnoticed.
                console.warn('[SD] Fetched ' + models.length + ' checkpoint(s) but matched no form field');
            }
        })
        .catch(function (e) {
            console.warn('[SD] Could not refresh model limits:', e);
        });
}

function hasRole(roles, role) {
    return (roles.filter(r => r.name.toLowerCase() === role.toLowerCase()).length > 0);
}

function setContextRoles(app) {
    let ctxRoles = page.context().roles;
    let roles = (app && app.userRoles ? app.userRoles : []);

    ctxRoles.user = hasRole(roles, 'accountusers');
    ctxRoles.api = hasRole(roles, 'apiusers');
    ctxRoles.userReader = hasRole(roles, 'accountusersreader');
    ctxRoles.roleReader = hasRole(roles, 'rolereaders');
    ctxRoles.permissionReader = hasRole(roles, 'permissionreaders');
    ctxRoles.author = hasRole(roles, 'articleauthors');
    ctxRoles.systemAdmin = hasRole(roles, 'systemadministrators');
    ctxRoles.accountAdmin = hasRole(roles, 'accountadministrators');
    ctxRoles.dataAdmin = hasRole(roles, 'dataadministrators');
    ctxRoles.objectAdmin = hasRole(roles, 'objectadministrators');
    ctxRoles.scriptExecutor = hasRole(roles, 'scriptexecutors');
    ctxRoles.admin = (ctxRoles.systemAdmin || ctxRoles.accountAdmin);

    // ISO 42001 roles (design §9A.1) — AM7 role names are CamelCase; context keys camelCase.
    ctxRoles.iso42001Tester = hasRole(roles, 'iso42001testers');
    ctxRoles.iso42001Reporter = hasRole(roles, 'iso42001reporters');
    ctxRoles.iso42001Certifier = hasRole(roles, 'iso42001certifiers');
    ctxRoles.iso42001Reader = hasRole(roles, 'iso42001readers');
    ctxRoles.iso42001Auditor = hasRole(roles, 'iso42001auditors');
    ctxRoles.iso42001Admin = hasRole(roles, 'iso42001administrators');
    ctxRoles.iso42001Any = (
        ctxRoles.iso42001Tester || ctxRoles.iso42001Reporter || ctxRoles.iso42001Certifier ||
        ctxRoles.iso42001Reader || ctxRoles.iso42001Auditor || ctxRoles.iso42001Admin || ctxRoles.admin
    );
}

export { init, refreshApplication, layout, pageLayout };
export default { init };
