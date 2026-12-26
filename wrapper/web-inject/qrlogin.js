/*
 * Tuli Stremio — device-link ("Log in with QR code") overlay.
 * Injected into the staged stremio-web bundle (android/app/src/main/assets/web/tuli/qrlogin.js).
 * NOT upstream code.
 *
 * Why: typing an email + password with a TV remote is painful. Stremio's own device-link
 * service (https://link.stremio.com, the same one stremio-core's `Link` model wraps) lets the
 * user scan a QR code with a phone, sign in there, and the TV polls until the auth key arrives.
 *
 * Flow (all against https://link.stremio.com, which sends Access-Control-Allow-Origin: *):
 *   1. GET  /api/v2/create?type=Create         -> {result:{code, link, qrcode}}
 *   2. render the QR image + the 4-char code + "go to link.stremio.com and enter CODE"
 *   3. poll GET /api/v2/read?type=Read&code=XX  every 2 s
 *        until the phone confirms -> {result:{authKey}}
 *   4. dispatch stremio-core: {action:'Ctx', args:{action:'Authenticate',
 *                                                 args:{type:'LoginWithToken', token: authKey}}}
 *   5. wait until ctx.profile.auth is non-null; upstream Routes.tsx then redirects /intro -> /
 *
 * The overlay only appears on the upstream /intro route when the profile is not authenticated,
 * and is dismissed with the remote's centre button (the Cancel button is focused) or BACK.
 * Existing reference: upstream/stremio-core/src/models/link.rs (LinkRequest::Create / Read).
 */
(function () {
    'use strict';

    var CREATE_URL = 'https://link.stremio.com/api/v2/create?type=Create';
    var READ_URL = 'https://link.stremio.com/api/v2/read?type=Read&code=';
    var READ_POLL_MS = 2000;
    var AUTH_POLL_MS = 500;
    var AUTH_TIMEOUT_MS = 10000;
    var CODE_MAX_AGE_MS = 5 * 60 * 1000;
    var ROUTE_CHECK_MS = 400;

    var st = {
        overlay: null,
        statusEl: null,
        codeEl: null,
        qrEl: null,
        cancelBtn: null,
        retryBtn: null,
        code: null,
        link: null,
        qr: null,
        createdAt: 0,
        readTimer: null,
        authTimer: null,
        routeTimer: null,
        busy: false,
        dismissed: false,
        signedIn: false
    };

    function isIntroRoute() {
        try {
            return /^#\/intro(\?|\/|$)/.test(window.location.hash || '');
        } catch (e) { return false; }
    }

    function getCore() {
        return window.core && typeof window.core.getState === 'function' && typeof window.core.dispatch === 'function'
            ? window.core
            : null;
    }

    function clearTimer(name) {
        if (st[name]) { clearTimeout(st[name]); clearInterval(st[name]); st[name] = null; }
    }

    function stopPolling() {
        clearTimer('readTimer');
        clearTimer('authTimer');
    }

    function setStatus(text, kind) {
        if (!st.statusEl) return;
        st.statusEl.textContent = text || '';
        st.statusEl.style.color = kind === 'error' ? '#ff8a8a' : kind === 'ok' ? '#8fe3a4' : '#c9c9d4';
    }

    // ---- UI -----------------------------------------------------------------------------------
    function buildOverlay() {
        if (st.overlay) return st.overlay;
        var root = document.createElement('div');
        root.id = 'tuli-qrlogin';
        root.setAttribute('role', 'dialog');
        root.setAttribute('aria-label', 'Log in with QR code');
        root.style.cssText = [
            'position:fixed', 'left:0', 'top:0', 'right:0', 'bottom:0', 'z-index:2147483000',
            'background:rgba(10,10,18,0.82)', 'display:flex', 'align-items:center', 'justify-content:center',
            'font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif', 'color:#fff'
        ].join(';');

        var card = document.createElement('div');
        card.style.cssText = [
            'width:480px', 'max-width:90vw', 'background:#1d1d2b', 'border-radius:16px',
            'padding:28px 32px 24px', 'box-shadow:0 18px 60px rgba(0,0,0,0.6)',
            'text-align:center', 'box-sizing:border-box'
        ].join(';');

        var title = document.createElement('div');
        title.textContent = 'Log in with your phone';
        title.style.cssText = 'font-size:26px;font-weight:700;margin-bottom:14px';
        card.appendChild(title);

        var qrWrap = document.createElement('div');
        qrWrap.style.cssText = 'display:flex;align-items:center;justify-content:center;margin:8px auto 14px;width:224px;height:224px;';
        var qr = document.createElement('img');
        qr.alt = 'QR code to log in';
        qr.style.cssText = 'width:224px;height:224px;background:#fff;border-radius:10px;display:none';
        qrWrap.appendChild(qr);
        var spinner = document.createElement('div');
        spinner.textContent = '…';
        spinner.style.cssText = 'font-size:44px;opacity:0.6';
        qrWrap.appendChild(spinner);
        card.appendChild(qrWrap);

        var codeRow = document.createElement('div');
        codeRow.style.cssText = 'font-size:18px;margin:4px 0 6px;color:#c9c9d4';
        codeRow.appendChild(document.createTextNode('Or open '));
        var linkSpan = document.createElement('span');
        linkSpan.textContent = 'link.stremio.com';
        linkSpan.style.cssText = 'color:#fff;font-weight:600';
        codeRow.appendChild(linkSpan);
        codeRow.appendChild(document.createTextNode(' and enter code'));
        card.appendChild(codeRow);

        var codeEl = document.createElement('div');
        codeEl.style.cssText = 'font-size:44px;font-weight:800;letter-spacing:10px;margin:0 0 10px';
        codeEl.textContent = '\u00a0';
        card.appendChild(codeEl);

        var statusEl = document.createElement('div');
        statusEl.style.cssText = 'min-height:22px;font-size:15px;margin-bottom:14px';
        statusEl.textContent = 'Creating a code…';
        card.appendChild(statusEl);

        var buttons = document.createElement('div');
        buttons.style.cssText = 'display:flex;gap:12px;justify-content:center';

        var retry = document.createElement('button');
        retry.type = 'button';
        retry.textContent = 'New code';
        retry.style.cssText = 'display:none;padding:10px 20px;border-radius:999px;border:2px solid #5865f2;background:transparent;color:#fff;font-size:16px;cursor:pointer;outline:none';
        retry.addEventListener('click', function (ev) { ev.preventDefault(); st.retryBtn.blur(); startCode(); });

        var cancel = document.createElement('button');
        cancel.type = 'button';
        cancel.textContent = 'Cancel';
        cancel.style.cssText = 'padding:10px 22px;border-radius:999px;border:2px solid transparent;background:#2f2f44;color:#fff;font-size:16px;cursor:pointer;outline:none';
        cancel.addEventListener('focus', function () { cancel.style.borderColor = '#8b93ff'; });
        cancel.addEventListener('blur', function () { cancel.style.borderColor = 'transparent'; });
        cancel.addEventListener('click', function (ev) { ev.preventDefault(); st.dismissed = true; close(); });
        cancel.addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); st.dismissed = true; close(); } });

        buttons.appendChild(retry);
        buttons.appendChild(cancel);
        card.appendChild(buttons);
        root.appendChild(card);
        document.body.appendChild(root);

        st.overlay = root;
        st.statusEl = statusEl;
        st.codeEl = codeEl;
        st.qrEl = qr;
        st.spinnerEl = spinner;
        st.cancelBtn = cancel;
        st.retryBtn = retry;
        return root;
    }

    function open() {
        buildOverlay();
        // Reset any previous state
        st.code = null; st.link = null; st.qr = null; st.createdAt = 0;
        st.busy = false;
        st.signedIn = false;
        st.qrEl.style.display = 'none';
        st.spinnerEl.style.display = 'block';
        st.codeEl.textContent = '\u00a0';
        st.retryBtn.style.display = 'none';
        setStatus('Creating a code…');
        try { st.cancelBtn.focus(); } catch (e) { /* ignore */ }
        startCode();
    }

    function close() {
        stopPolling();
        st.busy = false;
        if (st.overlay && st.overlay.parentNode) st.overlay.parentNode.removeChild(st.overlay);
        st.overlay = null; st.statusEl = null; st.codeEl = null; st.qrEl = null;
        st.spinnerEl = null; st.cancelBtn = null; st.retryBtn = null;
    }

    // ---- device-link flow --------------------------------------------------------------------
    function fetchJson(url) {
        return fetch(url, { method: 'GET', cache: 'no-store', credentials: 'omit' })
            .then(function (r) { return r.json(); });
    }

    function startCode() {
        stopPolling();
        if (!st.overlay) return;
        st.code = null; st.link = null; st.qr = null; st.createdAt = 0;
        st.qrEl.style.display = 'none';
        st.spinnerEl.style.display = 'block';
        st.codeEl.textContent = '\u00a0';
        st.retryBtn.style.display = 'none';
        setStatus('Creating a code…');
        fetchJson(CREATE_URL).then(function (data) {
            if (!st.overlay) return;
            var res = data && data.result;
            if (!res || !res.code) {
                setStatus('Could not create a login code. Check the TV internet connection.', 'error');
                st.retryBtn.style.display = 'inline-block';
                return;
            }
            st.code = res.code;
            st.link = res.link;
            st.qr = res.qrcode;
            st.createdAt = Date.now();
            st.qrEl.src = res.qrcode;
            st.qrEl.style.display = 'block';
            st.spinnerEl.style.display = 'none';
            st.codeEl.textContent = res.code;
            setStatus('Waiting for you to sign in…');
            scheduleRead();
        }).catch(function () {
            if (!st.overlay) return;
            setStatus('Could not reach link.stremio.com. Check the TV internet connection.', 'error');
            st.retryBtn.style.display = 'inline-block';
        });
    }

    function scheduleRead() {
        clearTimer('readTimer');
        st.readTimer = setTimeout(function () {
            if (!st.overlay || !st.code) return;
            if (Date.now() - st.createdAt > CODE_MAX_AGE_MS) { startCode(); return; }
            fetchJson(READ_URL + encodeURIComponent(st.code)).then(function (data) {
                if (!st.overlay) return;
                var res = data && data.result;
                if (res && res.authKey) {
                    loginWithToken(String(res.authKey));
                    return;
                }
                // error code 101 = not confirmed yet (or expired); keep polling until max age
                scheduleRead();
            }).catch(function () {
                scheduleRead();
            });
        }, READ_POLL_MS);
    }

    function isAuthenticated() {
        var core = getCore();
        if (!core) return Promise.resolve(false);
        return core.getState('ctx').then(function (ctx) {
            return !!(ctx && ctx.profile && ctx.profile.auth);
        }).catch(function () { return false; });
    }

    function loginWithToken(authKey) {
        clearTimer('readTimer');
        var core = getCore();
        if (!core) { setStatus('App is not ready yet. Try again.', 'error'); st.retryBtn.style.display = 'inline-block'; return; }
        st.busy = true;
        setStatus('Signing in…', 'ok');
        try {
            core.dispatch({
                action: 'Ctx',
                args: { action: 'Authenticate', args: { type: 'LoginWithToken', token: authKey } }
            });
        } catch (e) {
            st.busy = false;
            setStatus('Sign-in failed. Try again.', 'error');
            st.retryBtn.style.display = 'inline-block';
            return;
        }
        var started = Date.now();
        clearTimer('authTimer');
        st.authTimer = setInterval(function () {
            if (!st.overlay) { clearTimer('authTimer'); return; }
            isAuthenticated().then(function (ok) {
                if (!st.overlay) { clearTimer('authTimer'); return; }
                if (ok) {
                    clearTimer('authTimer');
                    st.busy = false;
                    st.signedIn = true;
                    setStatus('Signed in!', 'ok');
                    setTimeout(function () {
                        if (st.overlay) { st.dismissed = false; close(); }
                    }, 900);
                } else if (Date.now() - started > AUTH_TIMEOUT_MS) {
                    clearTimer('authTimer');
                    st.busy = false;
                    setStatus('Sign-in failed. Try again.', 'error');
                    st.retryBtn.style.display = 'inline-block';
                }
            });
        }, AUTH_POLL_MS);
    }

    // ---- route / auth watcher ------------------------------------------------------------------
    function tick() {
        var intro = isIntroRoute();
        if (!intro) {
            st.dismissed = false;   // returning to /intro re-opens the panel
            if (st.overlay) { close(); }
            return;
        }
        if (st.overlay || st.dismissed) return;
        if (!getCore()) return;
        isAuthenticated().then(function (ok) {
            if (ok) { if (st.overlay) close(); return; }
            if (!st.overlay && !st.dismissed && isIntroRoute()) open();
        });
    }

    function boot() {
        if (!document.body) { setTimeout(boot, 100); return; }
        // avoid stacking watchers if the script is evaluated twice
        if (window.__tuliQrLoginLoaded) return;
        window.__tuliQrLoginLoaded = true;
        window.addEventListener('hashchange', tick);
        st.routeTimer = setInterval(tick, ROUTE_CHECK_MS);
        tick();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot);
    } else {
        boot();
    }
})();
