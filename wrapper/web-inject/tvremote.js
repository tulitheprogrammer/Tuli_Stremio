/*
 * Tuli Stremio — Android TV remote (D-pad) behaviour layer.
 * Injected into the staged stremio-web bundle (assets/web/tuli/tvremote.js).
 * NOT upstream code. Upstream is desktop-first; this adapts it for a remote:
 *  - player: DOWN reveals the control bar and moves focus onto its buttons;
 *    LEFT/RIGHT move between control-bar buttons instead of seeking; UP hides
 *    the bar; OK toggles play/pause when no control is focused.
 *  - loader: hides the control bar while the buffering logo is visible and
 *    bounds the seasonal-symbol fallback so it cannot render full-screen.
 *  - details page: removes the episode-search text input from D-pad focus so
 *    the TV soft keyboard does not pop up during normal navigation.
 *  - back: exposes window.tuliHandleBack() for MainActivity's BACK handler.
 */
(function () {
    'use strict';
    if (window.__tuliTvRemote) return;
    window.__tuliTvRemote = true;

    var STYLE_ID = 'tuli-tvremote-style';
    function injectStyles() {
        if (document.getElementById(STYLE_ID)) return;
        var css = [
            /* Player control-bar focus ring for D-pad navigation */
            '[class*="control-bar-layer"] [data-tuli-focus="1"] {',
            '  outline: 3px solid rgba(255,255,255,0.95) !important;',
            '  outline-offset: -4px !important;',
            '  border-radius: 0.75rem !important;',
            '  background-color: rgba(255,255,255,0.16) !important;',
            '}',
            /* Keep control bar visible while a button inside it is focused */
            '.player-container[class*="player-container"] [class*="control-bar-layer"]:focus-within {',
            '  opacity: 1 !important;',
            '  pointer-events: auto !important;',
            '}',
            /* Hide the control bar while the buffering/logo loader is showing */
            'body.tuli-buffering-active [class*="control-bar-layer"],',
            'body.tuli-buffering-active [class*="nav-bar-layer"] {',
            '  opacity: 0 !important;',
            '  pointer-events: none !important;',
            '}',
            /* The player's side-drawer button (chevron at the right edge) is not
               reachable with the remote and only clutters the loader; hide it. */
            '[class*="player-container"] [class*="side-drawer-button-layer"] {',
            '  display: none !important;',
            '}',
            /* Hide the web player error layer while a native-player hand-off is in
               progress, so "Video is not supported" never flashes on screen. */
            'body.tuli-handoff-active [class*="error-layer"] {',
            '  display: none !important;',
            '}',
            /* Bound the Stremio symbol fallback in the player loader and keep the
               plain Stremio symbol instead of the seasonal (santa hat) artwork. */
            '[class*="buffering-layer"] img[class*="fallback"],',
            '[class*="buffering-layer"] img[class*="logo"] {',
            '  max-width: 12rem !important;',
            '  max-height: 12rem !important;',
            '  width: auto !important;',
            '  height: auto !important;',
            '  object-fit: contain !important;',
            '}',
            '[class*="buffering-layer"] img[class*="fallback"] {',
            '  content: normal !important;',
            '}',
            /* Leave room below the fixed horizontal nav bar when spatial navigation
               scrolls a board row into view (otherwise the thumb top is cut off). */
            '[class*="board-content"] {',
            '  scroll-padding-top: calc(var(--horizontal-nav-bar-size, 5.5rem) + 1rem) !important;',
            '  scroll-padding-bottom: 6rem !important;',
            '}'
        ].join('\n');
        var style = document.createElement('style');
        style.id = STYLE_ID;
        style.textContent = css;
        (document.head || document.documentElement).appendChild(style);
    }

    function isPlayerRoute() {
        try {
            return /^#\/player(\/|\?|$)/.test(window.location.hash || '');
        } catch (e) { return false; }
    }

    function isDetailsRoute() {
        try {
            return /^#\/(meta)?details?(\/|\?|$)/.test(window.location.hash || '');
        } catch (e) { return false; }
    }

    var focusedControl = null;
    function controlBar() {
        return document.querySelector('[class*="control-bar-layer"]');
    }
    function controlButtons() {
        var bar = controlBar();
        if (!bar) return [];
        /* Upstream renders each control as a Button (class contains "button-container") and
           gives it tabIndex -1. Match only those, not the flex wrapper containers. */
        var list = Array.prototype.slice.call(bar.querySelectorAll(
            '[class*="control-bar-button"][class*="button-container"], [class*="control-bar-buttons-menu-button"][class*="button-container"]'
        ));
        return list.filter(function (el) {
            if (el.disabled) return false;
            if (el.classList && el.classList.contains('disabled')) return false;
            var cs = window.getComputedStyle(el);
            return cs.display !== 'none' && cs.visibility !== 'hidden' && el.getBoundingClientRect().width > 0 && el.getBoundingClientRect().height > 0;
        });
    }
    function showPlayerControls() {
        var player = document.querySelector('[class*="player-container"]');
        if (!player) return false;
        try {
            player.dispatchEvent(new MouseEvent('mousemove', { bubbles: true }));
        } catch (e) { /* ignore */ }
        return true;
    }
    function focusControl(index) {
        var btns = controlButtons();
        if (!btns.length) return false;
        if (focusedControl) focusedControl.removeAttribute('data-tuli-focus');
        var i = Math.max(0, Math.min(btns.length - 1, index));
        focusedControl = btns[i];
        focusedControl.setAttribute('data-tuli-focus', '1');
        try { focusedControl.focus({ preventScroll: true }); } catch (e) { try { focusedControl.focus(); } catch (e2) {} }
        return true;
    }
    function blurControl() {
        if (focusedControl) {
            focusedControl.removeAttribute('data-tuli-focus');
            try { focusedControl.blur(); } catch (e) {}
        }
        focusedControl = null;
    }
    function controlFocusedInDom() {
        if (!focusedControl) return false;
        if (!document.contains(focusedControl)) { focusedControl = null; return false; }
        return document.activeElement === focusedControl;
    }

    function isFormTarget(t) {
        if (!t) return false;
        var tag = (t.tagName || '').toUpperCase();
        return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || t.isContentEditable === true;
    }

    /* ---- key handling (capture phase, before upstream shortcuts) ---------- */
    function onKeyDown(e) {
        if (e.key === 'Unidentified' && e.keyCode) return; /* handled by keyCode below */
        var player = isPlayerRoute();
        if (player) {
            if (e.key === 'ArrowDown') {
                if (isFormTarget(document.activeElement)) return;
                if (!controlFocusedInDom()) {
                    showPlayerControls();
                    if (focusControl(0)) {
                        e.stopImmediatePropagation();
                        e.preventDefault();
                    }
                } else {
                    e.stopImmediatePropagation();
                    e.preventDefault();
                }
                return;
            }
            if (e.key === 'ArrowUp') {
                if (controlFocusedInDom()) {
                    blurControl();
                    e.stopImmediatePropagation();
                    e.preventDefault();
                }
                return;
            }
            if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
                if (isFormTarget(document.activeElement)) return;
                if (controlFocusedInDom()) {
                    var btns = controlButtons();
                    var idx = btns.indexOf(focusedControl);
                    if (idx >= 0) {
                        focusControl(idx + (e.key === 'ArrowRight' ? 1 : -1));
                    }
                    e.stopImmediatePropagation();
                    e.preventDefault();
                }
                return;
            }
            if (e.key === 'Enter' || e.key === 'OK' || e.keyCode === 23) {
                if (controlFocusedInDom() && focusedControl) {
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    try { focusedControl.click(); } catch (err) {}
                    return;
                }
                /* Toggle play/pause by clicking the video surface (upstream
                   routes a single click on the video to onVideoClick). */
                if (!isFormTarget(document.activeElement)) {
                    var vc = document.querySelector('[class*="video-container"]');
                    if (vc) {
                        e.preventDefault();
                        e.stopImmediatePropagation();
                        try { vc.click(); } catch (err) {}
                    }
                }
                return;
            }
        }
        if (e.key === 'Backspace' && !isFormTarget(document.activeElement)) {
            /* Upstream binds Backspace to navigateHistory; let tuliHandleBack
               be the single source of truth for back navigation. */
            e.preventDefault();
            e.stopImmediatePropagation();
        }
    }

    function onKeyUp(e) {
        if (!isPlayerRoute()) return;
        if (controlFocusedInDom() && (e.key === 'ArrowLeft' || e.key === 'ArrowRight' || e.key === 'ArrowDown' || e.key === 'ArrowUp')) {
            e.stopImmediatePropagation();
            e.preventDefault();
        }
    }

    window.addEventListener('keydown', onKeyDown, true);
    window.addEventListener('keyup', onKeyUp, true);

    /* ---- loader / buffering visibility ----------------------------------- */
    var bufferingVisible = false;
    function updateBufferingState() {
        var layer = document.querySelector('[class*="buffering-layer"]');
        var visible = !!layer && layer.getBoundingClientRect().width > 0;
        if (visible !== bufferingVisible) {
            bufferingVisible = visible;
            document.body.classList.toggle('tuli-buffering-active', visible);
            if (visible) blurControl();
        }
    }

    /* ---- board: keep the focused thumb clear of the fixed nav bar ---------
     * The spatial-navigation polyfill calls element.scrollIntoView() when a
     * candidate is only partially visible, aligning the thumb's top with the
     * scrollport's top edge — which sits underneath the transparent nav/search
     * bar, so the top of the thumb is cut off. scroll-padding-top (injected
     * via CSS) fixes most scrollIntoView() calls; this guard handles the rest
     * (e.g. the 40px fallback scroll) by nudging the focused element down
     * whenever its top edge is hidden behind the nav bar. */
    function keepFocusedThumbVisible() {
        try {
            var a = document.activeElement;
            if (!a || a === document.body || a === document.documentElement) return;
            var content = a.closest('[class*="board-content"]');
            if (!content) return;
            var nav = document.querySelector('[class*="horizontal-nav-bar"]');
            var navBottom = nav ? nav.getBoundingClientRect().bottom : 0;
            var contentTop = content.getBoundingClientRect().top;
            var safeTop = Math.max(navBottom, contentTop);
            var rect = a.getBoundingClientRect();
            if (rect.height <= 0) return;
            if (rect.top < safeTop) {
                var delta = safeTop - rect.top + 4;
                content.scrollTop = Math.max(0, content.scrollTop - delta);
            } else if (rect.bottom > content.getBoundingClientRect().bottom) {
                var over = rect.bottom - content.getBoundingClientRect().bottom + 4;
                content.scrollTop = content.scrollTop + over;
            }
        } catch (e) { /* ignore */ }
    }

    /* ---- details page: keep the episode-search input out of D-pad focus --- */
    function skipDetailsSearchInputs() {
        if (!isDetailsRoute()) return;
        var inputs = document.querySelectorAll('.route-content input[type="text"], .route-content input[type="search"]');
        for (var i = 0; i < inputs.length; i++) {
            var inp = inputs[i];
            if (inp.closest('[class*="nav-bar"]') || inp.closest('[class*="floating-nav"]')) continue;
            if (inp.getAttribute('data-tuli-details-input') !== '1') {
                inp.setAttribute('data-tuli-details-input', '1');
                inp.setAttribute('tabindex', '-1');
            }
            if (document.activeElement === inp) {
                try { inp.blur(); } catch (e) {}
            }
        }
    }

    /* ---- suppress the Chromium default video poster (giant play icon) ------
     * On Android WebView, a <video> element with no poster and no decoded frame
     * draws a built-in placeholder: a black triangle inside a rounded ring,
     * stretched to the element's box. Stremio's player mounts the <video>
     * before the first frame is decoded, so this placeholder flashes full-screen
     * between selecting a stream and playback starting.
     * Setting any poster attribute (even a transparent pixel) replaces the
     * built-in placeholder; a transparent 1x1 GIF is invisible. */
    var TRANSPARENT_POSTER = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
    function patchVideoPosters() {
        var videos = document.querySelectorAll('video');
        for (var i = 0; i < videos.length; i++) {
            var v = videos[i];
            if (v.getAttribute('data-tuli-poster') === '1') continue;
            v.setAttribute('data-tuli-poster', '1');
            v.setAttribute('poster', TRANSPARENT_POSTER);
        }
    }

    /* Route/state changes: reset player focus on navigation. */
    var lastHash = window.location.hash;
    function onRouteChange() {
        if (window.location.hash === lastHash) return;
        lastHash = window.location.hash;
        blurControl();
        bufferingVisible = false;
        document.body.classList.remove('tuli-buffering-active');
        setTimeout(skipDetailsSearchInputs, 50);
    }

    var ticking = false;
    function tick() {
        ticking = false;
        onRouteChange();
        updateBufferingState();
        skipDetailsSearchInputs();
        patchVideoPosters();
        keepFocusedThumbVisible();
    }
    function scheduleTick() {
        if (ticking) return;
        ticking = true;
        setTimeout(tick, 60);
    }

    try {
        var mo = new MutationObserver(scheduleTick);
        mo.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'style'] });
    } catch (e) { /* ignore */ }
    window.addEventListener('hashchange', scheduleTick);
    window.addEventListener('focusin', function (e) {
        /* If D-pad navigation lands on the details search input, bounce it
           away so the soft keyboard does not open unprompted. */
        if (isDetailsRoute() && e.target && e.target.getAttribute && e.target.getAttribute('data-tuli-details-input') === '1') {
            try { e.target.blur(); } catch (err) {}
            if (!focusedControl) {
                var first = document.querySelector('[class*="video-list-item"], [class*="video-item"]');
                if (first) { try { first.focus(); } catch (err2) {} }
            }
        }
    }, true);

    /* ---- BACK handling ---------------------------------------------------- */
    window.tuliHandleBack = function () {
        /* QR login overlay open? dismiss it first. */
        var qr = document.getElementById('tuli-qrlogin');
        if (qr && qr.parentNode) {
            var btns = qr.querySelectorAll('button');
            var cancel = null;
            for (var bi = 0; bi < btns.length; bi++) {
                var b = btns[bi];
                if (window.getComputedStyle(b).display !== 'none' && window.getComputedStyle(b).visibility !== 'hidden') { cancel = b; }
            }
            if (cancel) { try { cancel.click(); } catch (e) {} }
            return true;
        }
        /* Native player has its own Activity; web back is never called there. */
        if (controlFocusedInDom()) {
            blurControl();
            return true;
        }
        var hash = window.location.hash || '#/';
        var path = hash.replace(/^#/, '') || '/';
        if (path === '/' || path === '') {
            return false; /* root: let the activity finish / go to launcher */
        }
        /* If on /player, prefer returning to the details/meta route. */
        try {
            if (/^\/player(\/|\?|$)/.test(path)) {
                var idx = window.history.state && window.history.state.idx;
                if (typeof idx === 'number' && idx > 0) {
                    window.history.back();
                } else {
                    window.location.hash = '#/';
                }
                return true;
            }
            var sidx = window.history.state && window.history.state.idx;
            if (typeof sidx === 'number' && sidx > 0) {
                window.history.back();
            } else {
                window.location.hash = '#/';
            }
            return true;
        } catch (e) {
            window.location.hash = '#/';
            return true;
        }
    };

    /* ---- kill View Transitions (full-screen play-icon/symbol snapshot flash) ----
     * stremio-web uses document.startViewTransition on every PUSH navigation.
     * On the TV that cross-fade briefly snapshots the previous route (the huge
     * scaled play icon / seasonal symbol) over the player while it loads.
     * Run the DOM update synchronously instead of animating a snapshot. */
    try {
        var runInstant = function (updateCallback) {
            var updated;
            try { updated = updateCallback(); } catch (e) { updated = Promise.reject(e); }
            var done = Promise.resolve(updated).then(function () { return undefined; });
            return {
                finished: done,
                ready: done,
                updateCallbackDone: done,
                skipTransition: function () {},
                types: new Set()
            };
        };
        try {
            Object.defineProperty(document, 'startViewTransition', {
                value: runInstant,
                configurable: true,
                writable: true
            });
        } catch (e) {
            document.startViewTransition = runInstant;
        }
    } catch (e) { /* ignore */ }

    injectStyles();
    scheduleTick();
})();
