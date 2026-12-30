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
            '}',
            /* Make the board thumb Dismiss 'x' reachable with the remote: it is
               shown on hover/focus-within only and lives in a div without tabindex. */
            '[data-tuli-dismiss="1"] {',
            '  outline: none !important;',
            '}',
            '[data-tuli-dismiss="1"]:focus,',
            '[class*="meta-item"]:has([data-tuli-dismiss="1"]:focus) [class*="dismiss-icon-layer"] {',
            '  opacity: 1 !important;',
            '  pointer-events: auto !important;',
            '}',
            '[data-tuli-dismiss="1"]:focus {',
            '  box-shadow: 0 0 0 0.2rem var(--foreground-color-primary, #fff) !important;',
            '  border-radius: 100% !important;',
            '}',
            /* ---- Glass effect (item 1) ------------------------------------------
               Frosted translucent surfaces for the floating UI: popups, modals,
               nav bars, search bar, action menus and the player menu layer. Uses
               backdrop-filter, supported by the Android WebView (Chromium 124). */
            ':root {',
            '  --tuli-glass-bg: color-mix(in srgb, var(--modal-background-color, #0f0d20) 55%, transparent);',
            '  --tuli-glass-bg-strong: color-mix(in srgb, var(--modal-background-color, #0f0d20) 72%, transparent);',
            '  --tuli-glass-border: rgba(255, 255, 255, 0.14);',
            '  --tuli-glass-shadow: 0 8px 32px rgba(0, 0, 0, 0.45), inset 0 1px 0 rgba(255,255,255,0.10);',
            '}',
            '[class*="modal-dialog-container"],',
            '[class*="action-menu"] [class*="menu-container"], [class*="menu-container"]:has([role="menu"]),',
            '[class*="popup-menu-container"], [class*="multiselect-menu-container"],',
            '[class*="player-container"] [class*="menu-layer"]',
            '{',
            '  background-color: var(--tuli-glass-bg-strong) !important;',
            '  -webkit-backdrop-filter: blur(22px) saturate(160%) !important;',
            '  backdrop-filter: blur(22px) saturate(160%) !important;',
            '  border: 1px solid var(--tuli-glass-border) !important;',
            '  box-shadow: var(--tuli-glass-shadow) !important;',
            '}',
            '[class*="horizontal-nav-bar-container"], [class*="vertical-nav-bar-container"],',
            '[class*="floating-nav"]',
            '{',
            '  background-color: color-mix(in srgb, var(--background-color-primary, #0c0b11) 55%, transparent) !important;',
            '  -webkit-backdrop-filter: blur(18px) saturate(150%) !important;',
            '  backdrop-filter: blur(18px) saturate(150%) !important;',
            '}',
            '[class*="horizontal-nav-bar-container"] {',
            '  border-bottom: 1px solid var(--tuli-glass-border) !important;',
            '}',
            '[class*="search-bar-container"], [class*="search-bar"] {',
            '  background-color: rgba(255, 255, 255, 0.08) !important;',
            '  -webkit-backdrop-filter: blur(16px) saturate(150%) !important;',
            '  backdrop-filter: blur(16px) saturate(150%) !important;',
            '  border: 1px solid var(--tuli-glass-border) !important;',
            '}',
            /* Action menu / popup rows pick up a soft glass hover/focus */
            '[role="menu"] [role="menuitem"]:focus,',
            '[role="menu"] [role="menuitem"]:hover {',
            '  background-color: rgba(255, 255, 255, 0.14) !important;',
            '  outline: none !important;',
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

    function isSearchRoute() {
        try {
            return /^#\/search(\/|\?|$)/.test(window.location.hash || '');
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

    /* ---- fast spatial navigation ------------------------------------------
     * Upstream's spatial-navigation-polyfill (spatial-navigation-polyfill.js,
     * bundled in main.js) recomputes getSpatialNavigationCandidates() several
     * times per arrow key: on the Board that walks the whole 2,900+ element
     * board-content subtree, calling getComputedStyle on ~5,000 nodes per key
     * press (~90-110 ms). On an Amlogic/TV class SoC that makes the D-pad feel
     * laggy. We intercept arrow keys in the capture phase on non-player routes
     * and pick the next element with a cached-rect geometric scan instead
     * (typically <10 ms for the ~400 focusable nodes on screen). Player routes
     * keep their own handling above; form inputs keep native caret movement. */
    var FAST_NAV_SELECTOR = [
        'a[href]',
        'button:not([disabled])',
        'input:not([disabled]):not([type="hidden"])',
        'select:not([disabled])',
        'textarea:not([disabled])',
        '[tabindex="0"]',
        '[data-tuli-dismiss="1"]',
    ].join(',');

    function fastNavVisible(el) {
        /* offsetParent is null for display:none elements; fixed elements are fine */
        if (el.offsetParent === null) {
            var cs = window.getComputedStyle(el);
            if (cs.position !== 'fixed') return false;
        }
        var r = el.getBoundingClientRect();
        return r.width >= 2 && r.height >= 2 &&
            r.bottom > 1 && r.right > 1 && r.top < window.innerHeight - 1 && r.left < window.innerWidth - 1;
    }

    function fastNavScore(el, curRect, dir) {
        var r = el.getBoundingClientRect();
        var primary, ortho, overlap;
        if (dir === 'right') {
            if (r.left < curRect.right - 6) return Infinity;
            primary = r.left - curRect.right;
            ortho = Math.max(0, r.top - curRect.top, curRect.top - r.top);
            overlap = Math.min(r.bottom, curRect.bottom) - Math.max(r.top, curRect.top);
        } else if (dir === 'left') {
            if (r.right > curRect.left + 6) return Infinity;
            primary = curRect.left - r.right;
            ortho = Math.max(0, r.top - curRect.top, curRect.top - r.top);
            overlap = Math.min(r.bottom, curRect.bottom) - Math.max(r.top, curRect.top);
        } else if (dir === 'down') {
            if (r.top < curRect.bottom - 6) return Infinity;
            primary = r.top - curRect.bottom;
            ortho = Math.max(0, r.left - curRect.left, curRect.left - r.left);
            overlap = Math.min(r.right, curRect.right) - Math.max(r.left, curRect.left);
        } else {
            if (r.bottom > curRect.top + 6) return Infinity;
            primary = curRect.top - r.bottom;
            ortho = Math.max(0, r.left - curRect.left, curRect.left - r.left);
            overlap = Math.min(r.right, curRect.right) - Math.max(r.left, curRect.left);
        }
        /* Same-row/column candidates (overlap > 0) always beat diagonal ones, then
           prefer the nearest element along the movement axis. */
        return primary + ortho * 0.4 + (overlap > 0 ? 0 : 150);
    }

    /* Fixed navigation chrome (top search + avatar, left tab rail) is not inside the
       board scroll container but must stay reachable with UP/LEFT from the board. */
    function fastNavChromeBonus(el) {
        if (el.closest('[class*="horizontal-nav-bar"], [class*="vertical-nav-bar"], [class*="floating-nav"]')) return -90;
        return 0;
    }

    function findFastNavTarget(dir) {
        var cur = document.activeElement;
        if (!cur || cur === document.body || cur === document.documentElement) return null;
        var curRect = cur.getBoundingClientRect();
        var els = document.querySelectorAll(FAST_NAV_SELECTOR);
        var best = null;
        var bestScore = Infinity;
        for (var i = 0; i < els.length; i++) {
            var el = els[i];
            if (el === cur || el.contains(cur) || cur.contains(el)) continue;
            if (!fastNavVisible(el)) continue;
            var s = fastNavScore(el, curRect, dir);
            if (s === Infinity) continue;
            s += fastNavChromeBonus(el);
            if (s < bestScore) { bestScore = s; best = el; }
        }
        return best;
    }

    function focusFastNavTarget(el) {
        if (!el) return false;
        try { el.focus({ preventScroll: true }); } catch (e) { try { el.focus(); } catch (e2) { return false; } }
        /* Ensure the focused element is scrolled into view inside its container,
           respecting the fixed nav bar (scroll-padding-top on board-content). */
        try {
            var r = el.getBoundingClientRect();
            var vh = window.innerHeight;
            if (r.top < 10 || r.bottom > vh - 10) el.scrollIntoView({ block: 'nearest', inline: 'nearest' });
        } catch (e) {}
        keepFocusedThumbVisible();
        return true;
    }

    /* No candidate in that direction: scroll the nearest scrollable ancestor (or the
       board content) instead of letting the polyfill rescan the whole subtree. */
    function fastNavScrollFallback(dir) {
        var cur = document.activeElement;
        if (!cur) return false;
        var el = cur.parentElement;
        while (el && el !== document.body) {
            var cs = window.getComputedStyle(el);
            if ((cs.overflowY === 'auto' || cs.overflowY === 'scroll' || cs.overflowY === 'overlay') && el.scrollHeight > el.clientHeight + 4) {
                if ((dir === 'down' || dir === 'up') && el.scrollHeight > el.clientHeight + 4) {
                    var step = Math.max(80, Math.round(el.clientHeight * 0.6));
                    var before = el.scrollTop;
                    el.scrollTop += (dir === 'down' ? step : -step);
                    return el.scrollTop !== before;
                }
            }
            if ((cs.overflowX === 'auto' || cs.overflowX === 'scroll' || cs.overflowX === 'overlay') && el.scrollWidth > el.clientWidth + 4) {
                if (dir === 'left' || dir === 'right') {
                    var hstep = Math.max(80, Math.round(el.clientWidth * 0.6));
                    var hbefore = el.scrollLeft;
                    el.scrollLeft += (dir === 'right' ? hstep : -hstep);
                    return el.scrollLeft !== hbefore;
                }
            }
            el = el.parentElement;
        }
        var bcs = document.querySelectorAll('[class*="board-content"]');
        for (var b = 0; b < bcs.length; b++) {
            var bc = bcs[b];
            if (bc.scrollHeight <= bc.clientHeight + 4) continue;
            if (dir === 'down' || dir === 'up') {
                var bstep = Math.max(80, Math.round(bc.clientHeight * 0.6));
                var bbefore = bc.scrollTop;
                bc.scrollTop += (dir === 'down' ? bstep : -bstep);
                return bc.scrollTop !== bbefore;
            }
        }
        return false;
    }

    /* An open action/multiselect menu (role="menu") handles its own UP/DOWN/Escape. */
    function openRoleMenu() {
        var menus = document.querySelectorAll('[role="menu"]');
        for (var i = 0; i < menus.length; i++) {
            var r = menus[i].getBoundingClientRect();
            if (r.width > 0 && r.height > 0) return menus[i];
        }
        return null;
    }
    function closeRoleMenu(menu) {
        try {
            menu.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }));
        } catch (e) { /* ignore */ }
    }

    function onFastNavKeyDown(e) {
        /* Only intercept arrow keys; leave everything else to upstream/our handlers. */
        var dir = null;
        if (e.key === 'ArrowLeft') dir = 'left';
        else if (e.key === 'ArrowRight') dir = 'right';
        else if (e.key === 'ArrowUp') dir = 'up';
        else if (e.key === 'ArrowDown') dir = 'down';
        else if (e.keyCode === 37) dir = 'left';
        else if (e.keyCode === 39) dir = 'right';
        else if (e.keyCode === 38) dir = 'up';
        else if (e.keyCode === 40) dir = 'down';
        if (!dir) return;
        if (isPlayerRoute()) return;
        if (isFormTarget(document.activeElement)) return; /* keep native caret movement in inputs */
        if (e.shiftKey || e.altKey || e.ctrlKey || e.metaKey) return;
        /* While an action menu is open, let the menu's own arrow-key handling move
           between its items; the fast navigator would otherwise jump back to the board. */
        if (openRoleMenu()) return;
        var target = findFastNavTarget(dir);
        if (!target) {
            /* No candidate in this direction: scroll instead of letting the polyfill
               rescan the whole board subtree (which is the lag we are avoiding). */
            if (fastNavScrollFallback(dir)) {
                e.preventDefault();
                e.stopImmediatePropagation();
            }
            return;
        }
        e.preventDefault();
        e.stopImmediatePropagation();
        focusFastNavTarget(target);
    }

    /* ---- long-press OK on a board thumb opens its action menu (items 2 & 6) --
     * Remote OK arrives as Enter keydown -> keyup. We swallow the keydown (so the
     * WebView does not synthesize a click that navigates), start a timer, and if
     * the key is released before the timer fires we perform the normal click. If
     * the key is still held when the timer fires, we open the item's menu instead:
     * the same menu the "…" corner button opens (Play / Details / Dismiss / Mark
     * watched / Remove). That makes both the "…" menu and the Dismiss "x" action
     * reachable with the remote. */
    var LONG_PRESS_MS = 550;     /* fallback timer for devices that do not send repeats */
    var LONG_PRESS_REPEAT_MS = 320; /* first repeat keydown this late => long press */
    var thumbPress = null;
    function isOkKey(e) {
        return e.key === 'Enter' || e.key === 'OK' || e.keyCode === 13 || e.keyCode === 23;
    }
    function focusedThumbLink() {
        var a = document.activeElement;
        if (!a || a.tagName !== 'A') return null;
        if (!a.matches || !a.matches('a[class*="meta-item-link"]')) return null;
        return a;
    }
    function thumbMenuButton(link) {
        var item = link.closest ? link.closest('[class*="meta-item-container"]') : null;
        if (!item) return null;
        return item.querySelector('button[class*="menu-label-container"], button[class*="trigger"]');
    }
    function openThumbMenu(link) {
        var btn = thumbMenuButton(link);
        if (!btn) return false;
        try { btn.click(); } catch (e) { return false; }
        return true;
    }
    function fireThumbLongPress(press) {
        if (press.fired) return;
        press.fired = true;
        clearTimeout(press.timer);
        if (!openThumbMenu(press.link)) {
            /* item has no options menu: fall back to normal activation */
            thumbPress = null;
            try { press.link.click(); } catch (err) {}
        }
    }
    function onThumbPressDown(e) {
        if (!isOkKey(e)) return;
        if (thumbPress) {
            /* Held: the key auto-repeats. The first late repeat (or the fallback timer)
               is the long press; swallow every repeat and the following keyup. */
            e.preventDefault();
            e.stopImmediatePropagation();
            if (!thumbPress.fired && (e.repeat || (Date.now() - thumbPress.startedAt) >= LONG_PRESS_REPEAT_MS)) {
                fireThumbLongPress(thumbPress);
            }
            return;
        }
        if (isPlayerRoute() || isFormTarget(document.activeElement)) return;
        var link = focusedThumbLink();
        if (!link) return;
        e.preventDefault();
        e.stopImmediatePropagation();
        var press = { link: link, fired: false, startedAt: Date.now(), timer: null };
        press.timer = setTimeout(function () { fireThumbLongPress(press); }, LONG_PRESS_MS);
        thumbPress = press;
    }
    function onThumbPressUp(e) {
        if (!isOkKey(e) || !thumbPress) return;
        var press = thumbPress;
        thumbPress = null;
        e.preventDefault();
        e.stopImmediatePropagation();
        clearTimeout(press.timer);
        if (!press.fired) {
            try { press.link.click(); } catch (err) {}
        }
    }
    window.addEventListener('keydown', onThumbPressDown, true);
    window.addEventListener('keyup', onThumbPressUp, true);

    window.addEventListener('keydown', onFastNavKeyDown, true);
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

    /* ---- details page: initial focus + episode-search guard ----------------- */
    /* Upstream stremio-web (desktop-first) leaves focus on <body> when a details
       page opens, so the first remote OK does nothing. Focus the Resume/Play
       button when present, otherwise the first stream in the stream list. */
    function detailsPrimaryTarget() {
        /* Resume / Play primary action (PlayButton renders with class "play-button") */
        var btns = document.querySelectorAll('[class*="play-button"]');
        for (var i = 0; i < btns.length; i++) {
            var b = btns[i];
            var r = b.getBoundingClientRect();
            if (r.width > 0 && r.height > 0 && !b.disabled) return b;
        }
        /* Otherwise the first stream item (a[class*="stream-"], class contains "stream-gtKed") */
        var streams = document.querySelectorAll('[class*="streams-container"] a[class*="stream"], [class*="stream-list"] a[class*="stream"]');
        if (!streams.length) {
            /* class hashes change per build; fall back to any anchor inside a streams layer */
            var sc = document.querySelector('[class*="streams-"]');
            if (sc) streams = sc.querySelectorAll('a');
        }
        for (var j = 0; j < streams.length; j++) {
            var sr = streams[j].getBoundingClientRect();
            if (sr.width > 0 && sr.height > 0) return streams[j];
        }
        return null;
    }

    function focusDetailsPrimary() {
        if (!isDetailsRoute()) return false;
        var a = document.activeElement;
        if (a && a !== document.body && a !== document.documentElement) return false; /* user already focused something */
        var target = detailsPrimaryTarget();
        if (!target) return false;
        try { target.focus({ preventScroll: true }); } catch (e) { try { target.focus(); } catch (e2) { return false; } }
        keepFocusedThumbVisible();
        return true;
    }

    /* ---- board thumbs: make the Dismiss 'x' reachable with the remote -------
       Upstream shows the dismiss icon only on :hover/:focus-within via CSS
       (opacity 0; pointer-events none), and it is a div without tabindex, so a
       remote cannot focus it. Give the dismiss layer a focusable role and let
       the focused state show it, like a hover would. */
    function makeDismissFocusable() {
        var layers = document.querySelectorAll('[class*="meta-item"] [class*="dismiss-icon-layer"]');
        for (var i = 0; i < layers.length; i++) {
            var el = layers[i];
            if (el.getAttribute('data-tuli-dismiss') === '1') continue;
            el.setAttribute('data-tuli-dismiss', '1');
            el.setAttribute('tabindex', '0');
            el.setAttribute('role', 'button');
            el.setAttribute('aria-label', el.title || 'Dismiss');
        }
    }
    function onDismissActivate(e) {
        var t = e.target;
        if (!t || !t.getAttribute || t.getAttribute('data-tuli-dismiss') !== '1') return;
        if (e.key === 'Enter' || e.key === 'OK' || e.keyCode === 23) {
            e.preventDefault();
            e.stopImmediatePropagation();
            try { t.click(); } catch (err) {}
        }
    }
    window.addEventListener('keydown', onDismissActivate, true);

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
        /* Item 3: details page — focus Resume/Play, else the first stream. */
        for (var df = 0; df < 12; df++) {
            setTimeout(focusDetailsPrimary, 120 + df * 150);
        }
        /* Item 9: actor/genre search results — never auto-open the search input;
           focus the first thumb in the results board instead. */
        if (isSearchRoute() && /[?&](search|query)=/.test(window.location.hash || '')) {
            for (var sf = 0; sf < 12; sf++) {
                setTimeout(focusFirstSearchResult, 150 + sf * 150);
            }
        }
    }

    /* Search route reached from an actor pill / discover link: upstream
       useNavbarSearch focuses the search <input> on route enter, which opens
       the TV soft keyboard. Move focus to the first visible result thumb instead. */
    function firstVisibleMetaItem() {
        var all = document.querySelectorAll('a[class*="meta-item-link"]');
        for (var i = 0; i < all.length; i++) {
            var r = all[i].getBoundingClientRect();
            if (r.width > 0 && r.height > 0) return all[i];
        }
        return null;
    }

    function focusFirstSearchResult() {
        if (!isSearchRoute()) return false;
        var first = firstVisibleMetaItem();
        if (!first) return false;
        var a = document.activeElement;
        var onBody = a === document.body || a === document.documentElement || !a;
        var onInput = a && a.tagName === 'INPUT';
        if (onInput || onBody) {
            if (onInput) { try { a.blur(); } catch (e) {} }
            try { first.focus({ preventScroll: true }); } catch (e) { try { first.focus(); } catch (e2) { return false; } }
            keepFocusedThumbVisible();
            return true;
        }
        return false;
    }

    var ticking = false;
    function tick() {
        ticking = false;
        onRouteChange();
        updateBufferingState();
        skipDetailsSearchInputs();
        patchVideoPosters();
        keepFocusedThumbVisible();
        makeDismissFocusable();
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
        /* Actor/genre search results: upstream auto-focuses the search input;
           keep it blurred and focus the first result thumb instead. */
        if (isSearchRoute() && e.target && e.target.tagName === 'INPUT' && /[?&](search|query)=/.test(window.location.hash || '')) {
            try { e.target.blur(); } catch (err3) {}
            if (!window.__tuliSkippingSearchInput) {
                window.__tuliSkippingSearchInput = true;
                setTimeout(function () {
                    window.__tuliSkippingSearchInput = false;
                    focusFirstSearchResult();
                }, 0);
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
        /* An open action menu (thumb "…" / long-press) closes on BACK first, and focus
           returns to the thumb (not the "…" trigger, which would reopen the menu on OK). */
        var openMenu = openRoleMenu();
        if (openMenu) {
            closeRoleMenu(openMenu);
            var triggerFocused = document.activeElement;
            setTimeout(function () {
                if (triggerFocused && triggerFocused.closest) {
                    var item = triggerFocused.closest('[class*="meta-item-container"]');
                    var link = item && item.querySelector('a[class*="meta-item-link"]');
                    if (link) { try { link.focus({ preventScroll: true }); } catch (e) { try { link.focus(); } catch (e2) {} } }
                }
            }, 0);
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
            /* Details route: upstream stremio-web inserts an intermediate
               "/detail/<type>/<id>?season=N" history entry for deep-linked
               episode pages, so a plain history.back() lands on the same series
               page instead of the board. Navigate straight to the stored origin
               (the route that opened the details page) when it is known and
               differs, else to the board. */
            if (/^\/(?:meta)?details?\//.test(path)) {
                var usr = (window.history.state && window.history.state.usr) || null;
                var from = usr && usr.from;
                var origin = null;
                if (from && typeof from === 'object') {
                    origin = (from.pathname || '') + (from.search || '');
                } else if (typeof from === 'string') {
                    origin = from;
                }
                if (origin && origin !== '/' && origin !== path.split('?')[0]) {
                    window.location.hash = '#' + origin;
                    return true;
                }
                window.location.hash = '#/';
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
