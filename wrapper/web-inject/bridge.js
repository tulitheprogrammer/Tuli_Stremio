/*
 * Tuli Stremio native bridge — injected into the staged stremio-web bundle
 * (android/app/src/main/assets/web/tuli/bridge.js). NOT upstream code.
 *
 * Responsibilities:
 *   - expose `window.TuliBridge` to the web app:
 *       playNative(url, opts) -> hands a loopback stream URL to the Android
 *                               native player (Media3/ExoPlayer), which opens
 *                               over the WebView.
 *       stopNative()          -> dismisses the native player
 *       serverStatus()        -> Promise<{ready, url}> from the Android service
 *   - optionally auto-hand-off: when the upstream web player starts loading a
 *     playback URL that points at the loopback streaming server AND the user
 *     enabled "native player" (default: on for http/https loopback URLs that
 *     are not HLS manifests), call playNative so Media3 handles HTTP range
 *     streaming natively. HLS (.m3u8) is left to the web player unless
 *     window.__TULI__.nativeHls is true, so that subtitle burned-in behavior of
 *     upstream stremio-video stays intact by default.
 *
 * The bridge never talks to the network itself; all fetch calls go to the
 * loopback origin only.
 */
(function () {
    'use strict';

    var TULI = window.__TULI__ || {};
    var native = window[TULI.nativeBridgeName || 'TuliNative'] || null;

    function hasNative() {
        return !!(native && typeof native.play === 'function');
    }

    function isLoopbackUrl(url) {
        try {
            var u = new URL(url, location.href);
            var lb = TULI.loopback || { host: '127.0.0.1', port: 11470 };
            return u.hostname === lb.host && String(u.port || '80') === String(lb.port);
        } catch (e) {
            return false;
        }
    }

    function isHls(url) {
        return /\.m3u8(\?|#|$)/i.test(url || '');
    }

    /** Direct https media URLs handed out by addons / debrid services (Comet, TorBox, ...). */
    function isDirectHttps(url) {
        return /^https:\/\//i.test(url || '');
    }

    var bridge = {
        available: hasNative(),
        loopbackOrigin: (TULI.loopback && TULI.loopback.origin) || 'http://127.0.0.1:11470',
        isLoopbackUrl: isLoopbackUrl,
        isDirectHttps: isDirectHttps,

        /** Hand a stream URL to the native Media3 player. Returns true if accepted. */
        playNative: function (url, opts) {
            if (!hasNative()) return false;
            if (!isLoopbackUrl(url) && !isDirectHttps(url)) return false;
            opts = opts || {};
            var payload = {
                url: String(url),
                title: opts.title ? String(opts.title) : '',
                subtitle: opts.subtitle ? String(opts.subtitle) : '',
                startPositionMs: Number(opts.startPositionMs || 0) || 0,
                // Subtitles discovered by upstream stremio-web (VTT/SRT URLs).
                subtitles: Array.isArray(opts.subtitles) ? opts.subtitles.slice(0, 20).map(function (s) {
                    return { url: String(s.url || ''), lang: String(s.lang || ''), label: String(s.label || '') };
                }).filter(function (s) { return isLoopbackUrl(s.url) || /^https?:\/\//i.test(s.url); }) : []
            };
            try {
                native.play(JSON.stringify(payload));
                return true;
            } catch (e) {
                console.error('TuliBridge.playNative failed', e);
                return false;
            }
        },

        stopNative: function () {
            if (!hasNative()) return;
            try { native.stop(); } catch (e) { /* ignore */ }
        },

        /** Ask the Android side for the streaming-server readiness. */
        serverStatus: function () {
            return new Promise(function (resolve) {
                if (!native || typeof native.serverStatus !== 'function') {
                    // Fall back to a direct loopback probe (works in any WebView
                    // that allows mixed content to 127.0.0.1).
                    fetch(bridge.loopbackOrigin + '/settings', { method: 'GET', cache: 'no-store' })
                        .then(function (r) { resolve({ ready: r.ok || r.status < 500, url: bridge.loopbackOrigin + '/', status: r.status }); })
                        .catch(function () { resolve({ ready: false, url: bridge.loopbackOrigin + '/', status: 0 }); });
                    return;
                }
                try {
                    var raw = native.serverStatus();
                    var data = raw ? JSON.parse(raw) : {};
                    resolve({ ready: !!data.ready, url: data.url || bridge.loopbackOrigin + '/', status: data.httpStatus || 0 });
                } catch (e) {
                    resolve({ ready: false, url: bridge.loopbackOrigin + '/', status: 0 });
                }
            });
        }
    };

    window.TuliBridge = bridge;

    // --- Optional automatic hand-off of <video> sources to the native player -----------------
    // We only observe elements created by upstream stremio-video; we never modify upstream code.
    // Default: auto hand-off disabled unless the native host sets data-tuli-native-player="1"
    // on <html>, so that the web player remains fully functional in a browser.
    var autoNative = document.documentElement.getAttribute('data-tuli-native-player') === '1';

    function maybeIntercept(video) {
        if (!autoNative || !hasNative()) return;
        var src = video.currentSrc || video.src;
        if (!src || !isLoopbackUrl(src)) return;
        if (isHls(src) && !TULI.nativeHls) return;
        // Only intercept once per element/url to avoid loops.
        if (video.dataset && video.dataset.tuliHanded === src) return;
        if (video.dataset) video.dataset.tuliHanded = src;
        if (bridge.playNative(src, { startPositionMs: Math.round((video.currentTime || 0) * 1000) })) {
            try { video.pause(); } catch (e) { /* ignore */ }
            console.info('TuliBridge: handed', src, 'to native player');
        }
    }

    try {
        var mo = new MutationObserver(function (mutations) {
            for (var i = 0; i < mutations.length; i++) {
                var added = mutations[i].addedNodes;
                for (var j = 0; j < added.length; j++) {
                    var n = added[j];
                    if (n.nodeType !== 1) continue;
                    if (n.tagName === 'VIDEO') {
                        n.addEventListener('loadedmetadata', function (ev) { maybeIntercept(ev.target); });
                        n.addEventListener('play', function (ev) { maybeIntercept(ev.target); });
                    } else if (n.querySelectorAll) {
                        var vids = n.querySelectorAll('video');
                        for (var k = 0; k < vids.length; k++) {
                            vids[k].addEventListener('loadedmetadata', function (ev) { maybeIntercept(ev.target); });
                            vids[k].addEventListener('play', function (ev) { maybeIntercept(ev.target); });
                        }
                    }
                }
            }
        });
        mo.observe(document.documentElement, { childList: true, subtree: true });
    } catch (e) {
        console.warn('TuliBridge: MutationObserver unavailable', e);
    }

    // --- Native fallback for "Video is not supported" on direct https streams ----------------
    // stremio-web routes every stream through the streaming server probe/transcode. For direct
    // https file URLs resolved by debrid addons (Comet/TorBox/RealDebrid) the probe fails on
    // Android (no ffmpeg bundled) and Chromium cannot decode E-AC3/HEVC tracks anyway. When the
    // web player surfaces the HTML5 "Video is not supported" error (code 83), hand the selected
    // direct https stream URL to the native Media3 player, which uses the TV's decoders.
    var lastHandedUrl = null;
    var handingOff = false;

    function findErrorLayer() {
        var els = document.querySelectorAll('[class*="error-layer"]');
        for (var i = 0; i < els.length; i++) {
            var el = els[i];
            if (el.offsetParent !== null && /not supported/i.test(el.innerText || '')) return el;
        }
        return null;
    }

    function selectedPlayerStream() {
        try {
            if (!window.core || typeof window.core.getState !== 'function') return Promise.resolve(null);
            return Promise.resolve(window.core.getState('player')).then(function (p) {
                if (!p || !p.selected || !p.selected.stream) return null;
                return {
                    url: p.selected.stream.url || '',
                    name: p.selected.stream.name || '',
                    title: p.title || '',
                    subtitles: Array.isArray(p.subtitles) ? p.subtitles : []
                };
            }).catch(function () { return null; });
        } catch (e) {
            return Promise.resolve(null);
        }
    }

    function hideErrorLayer() {
        // CSS in tvremote.js hides [class*="error-layer"] while body has this class.
        try { document.body.classList.add('tuli-handoff-active'); } catch (e) { /* ignore */ }
    }
    function clearErrorLayerHide() {
        try { document.body.classList.remove('tuli-handoff-active'); } catch (e) { /* ignore */ }
    }

    function maybeHandOffUnsupported() {
        if (!hasNative() || handingOff) return;
        if (!findErrorLayer()) return;
        // The error layer is on screen right now. Hide it synchronously (before the
        // next paint) so "Video is not supported" never flashes while we resolve
        // the stream URL and open the native player.
        hideErrorLayer();
        handingOff = true;
        selectedPlayerStream().then(function (sel) {
            handingOff = false;
            if (!sel || !isDirectHttps(sel.url)) { clearErrorLayerHide(); return; }
            if (lastHandedUrl === sel.url) { clearErrorLayerHide(); return; }
            // Only hand off actual media files, not HLS manifests (web player handles HLS).
            if (isHls(sel.url)) { clearErrorLayerHide(); return; }
            var subtitles = (sel.subtitles || []).slice(0, 20).map(function (s) {
                return { url: String(s.url || ''), lang: String(s.lang || ''), label: String(s.label || s.lang || '') };
            });
            var ok = bridge.playNative(sel.url, {
                title: sel.title || sel.name,
                startPositionMs: 0,
                subtitles: subtitles
            });
            if (ok) {
                lastHandedUrl = sel.url;
                // Return the web UI to the previous route so BACK from the native player lands
                // on the details page rather than the "Video is not supported" error screen.
                try {
                    if (typeof window.tuliHandleBack === 'function') window.tuliHandleBack();
                } catch (e) { /* ignore */ }
            } else {
                clearErrorLayerHide();
            }
        });
    }

    try {
        var errObserver = new MutationObserver(function () {
            if (handingOff) return;
            if (findErrorLayer()) maybeHandOffUnsupported();
        });
        errObserver.observe(document.documentElement, { childList: true, subtree: true, characterData: true });
        window.addEventListener('hashchange', function () {
            if (!/^#\/player(\/|\?|$)/.test(window.location.hash || '')) {
                lastHandedUrl = null;
                clearErrorLayerHide();
            }
        });
    } catch (e) { /* ignore */ }

    // Tell the native host that the injected layer is alive (used by MainActivity logs/tests).
    try {
        if (native && typeof native.onWebReady === 'function') native.onWebReady();
    } catch (e) { /* ignore */ }
})();
