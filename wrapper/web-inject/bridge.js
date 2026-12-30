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

    /* ------------------------------------------------------------------------------------
     * Best-stream selection (issue #7 / item 10)
     * ------------------------------------------------------------------------------------
     * Ranks the candidate streams from the details/meta-details state by configurable
     * preferences: max resolution (default 2160p/4K), HDR preference, preferred audio
     * language. Pure functions so they can be unit-tested in node without a DOM.
     * ------------------------------------------------------------------------------------ */
    var DEFAULT_PREFS = {
        maxResolutionHeight: 2160,
        preferredAudioLanguage: '',
        preferHdr: true
    };

    var LANG_WORDS = {
        english: 'en', hebrew: 'he', russian: 'ru', spanish: 'es', french: 'fr',
        german: 'de', italian: 'it', arabic: 'ar', portuguese: 'pt', greek: 'el',
        ukrainian: 'uk', hindi: 'hi', japanese: 'ja', korean: 'ko', chinese: 'zh'
    };

    /** Parses hints from a stream's name/description the way addons write them. */
    function parseStreamCandidate(name, url, description, source) {
        var text = String(name || '') + ' ' + String(description || '');
        var lower = text.toLowerCase();
        var height = 0;
        if (/\b(2160p?|4k|uhd)\b/.test(lower)) height = 2160;
        else if (/\b(1440p?|2k)\b/.test(lower)) height = 1440;
        else if (/\b1080p?\b/.test(lower)) height = 1080;
        else if (/\b720p?\b/.test(lower)) height = 720;
        else if (/\b(480p?|sd)\b/.test(lower)) height = 480;
        var hdr = /\b(hdr|hdr10|hdr10\+|dv|dolby\s*vision)\b/.test(lower);
        var langs = [];
        Object.keys(LANG_WORDS).forEach(function (word) {
            if (new RegExp('\\b' + word + '\\b').test(lower) && langs.indexOf(LANG_WORDS[word]) < 0) {
                langs.push(LANG_WORDS[word]);
            }
        });
        ['en', 'he', 'ru', 'es', 'fr', 'de', 'ar', 'pt', 'multi'].forEach(function (code) {
            if (new RegExp('\\b' + code + '\\b').test(lower) && langs.indexOf(code) < 0) langs.push(code);
        });
        var br = /\b(\d{3,5})\s*(?:kbps|kb\/s|kbit)\b/.exec(lower);
        return {
            name: String(name || ''),
            url: String(url || ''),
            description: String(description || ''),
            source: String(source || ''),
            height: height,
            hdr: hdr,
            audioLanguages: langs,
            bitrateKbps: br ? parseInt(br[1], 10) || 0 : 0,
            index: 0
        };
    }

    /** Same ordering as StreamRanker.rank on the Android side. */
    function rankStreamCandidates(candidates, prefs) {
        prefs = prefs || DEFAULT_PREFS;
        var preferred = String(prefs.preferredAudioLanguage || '').toLowerCase().trim();
        function audioScore(c) {
            if (!preferred) return 0;
            if (c.audioLanguages.indexOf(preferred) >= 0) return 2;
            if (!c.audioLanguages.length) return 1;
            return 0;
        }
        function resScore(c) {
            if (c.height <= 0) return 0;
            if (c.height <= prefs.maxResolutionHeight) return c.height;
            return prefs.maxResolutionHeight - (c.height - prefs.maxResolutionHeight) * 10;
        }
        return candidates.slice().sort(function (a, b) {
            return (audioScore(b) - audioScore(a)) ||
                (resScore(b) - resScore(a)) ||
                ((prefs.preferHdr ? (b.hdr ? 1 : 0) - (a.hdr ? 1 : 0) : 0)) ||
                (b.bitrateKbps - a.bitrateKbps) ||
                (a.index - b.index);
        });
    }

    function bestStreamCandidate(candidates, prefs) {
        var ranked = rankStreamCandidates(candidates, prefs);
        return ranked.length ? ranked[0] : null;
    }

    /**
     * Flattens the meta-details `streams` buckets (one per addon) into candidates.
     * Each item in the upstream state has `name`, `description`, `url`/`externalUrl` and
     * `behaviorHints`; some addons only expose `sources` or `infoHash`.
     */
    function collectStreamCandidates(metaDetails) {
        var out = [];
        if (!metaDetails || !Array.isArray(metaDetails.streams)) return out;
        var idx = 0;
        metaDetails.streams.forEach(function (bucket) {
            var content = bucket && bucket.content;
            var list = [];
            if (content && Array.isArray(content.content)) list = content.content;
            else if (Array.isArray(content)) list = content;
            list.forEach(function (s) {
                if (!s || typeof s !== 'object') return;
                var url = s.url || s.externalUrl || '';
                if (!url) return;
                var c = parseStreamCandidate(
                    s.name || '',
                    url,
                    s.description || '',
                    s.title || (bucket.addon && bucket.addon.name) || ''
                );
                c.index = idx++;
                out.push(c);
            });
        });
        return out;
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

        /**
         * Returns a Promise resolving to the best-ranked stream candidate for the current
         * meta-details state (or the current player selection as a fallback). Pure
         * ranking is exposed on `TuliBridge._internal` for tests.
         */
        bestStream: function (metaDetails) {
            return resolveBestStream(metaDetails);
        },

        /** Read/set the ranking preferences (max resolution, HDR, preferred audio language). */
        getPlaybackPreferences: function () {
            return Object.assign({}, DEFAULT_PREFS, (TULI && TULI.playbackPreferences) || {});
        },
        setPlaybackPreferences: function (prefs) {
            TULI.playbackPreferences = Object.assign({}, DEFAULT_PREFS, (TULI && TULI.playbackPreferences) || {}, prefs || {});
            return TULI.playbackPreferences;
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

    bridge._internal = {
        parseStreamCandidate: parseStreamCandidate,
        rankStreamCandidates: rankStreamCandidates,
        bestStreamCandidate: bestStreamCandidate,
        collectStreamCandidates: collectStreamCandidates,
        DEFAULT_PREFS: DEFAULT_PREFS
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
                var sel = p.selected.stream;
                return {
                    url: sel.url || sel.externalUrl || '',
                    name: sel.name || '',
                    title: p.title || '',
                    subtitles: Array.isArray(p.subtitles) ? p.subtitles : []
                };
            }).catch(function () { return null; });
        } catch (e) {
            return Promise.resolve(null);
        }
    }

    /**
     * Resolves the best-ranked stream candidate for the given meta-details state
     * (or the current player selection when no state is passed). Returns null when no
     * candidate can be ranked. Preferences come from `TULI.playbackPreferences` with the
     * defaults above.
     */
    function resolveBestStream(metaDetails) {
        var prefs = (TULI && TULI.playbackPreferences) ? TULI.playbackPreferences : DEFAULT_PREFS;
        if (!metaDetails) {
            if (!window.core || typeof window.core.getState !== 'function') return Promise.resolve(null);
            return Promise.resolve(window.core.getState('meta_details')).then(function (md) {
                var best = bestStreamCandidate(collectStreamCandidates(md), prefs);
                if (best && best.url) return best;
                return selectedPlayerStream().then(function (sel) {
                    if (!sel || !sel.url) return null;
                    return parseStreamCandidate(sel.name, sel.url, '', 'selected');
                });
            }).catch(function () { return null; });
        }
        var b = bestStreamCandidate(collectStreamCandidates(metaDetails), prefs);
        return Promise.resolve(b);
    }

    function hideErrorLayer() {
        // CSS in tvremote.js hides [class*="error-layer"] while body has this class.
        try { document.body.classList.add('tuli-handoff-active'); } catch (e) { /* ignore */ }
    }
    function clearErrorLayerHide() {
        try { document.body.classList.remove('tuli-handoff-active'); } catch (e) { /* ignore */ }
    }

    /**
     * Picks the stream URL to hand to the native player: prefers the best-ranked direct
     * HTTPS non-HLS candidate from the meta-details stream list (per playback preferences),
     * falling back to the user's selected stream. Returns a Promise of {url, name}.
     */
    function pickHandOffCandidate(sel) {
        var prefs = (TULI && TULI.playbackPreferences) ? TULI.playbackPreferences : DEFAULT_PREFS;
        function usable(url) { return isDirectHttps(url) && !isHls(url); }
        function fallback() {
            if (sel && usable(sel.url)) return { url: sel.url, name: sel.name || '' };
            return null;
        }
        if (!window.core || typeof window.core.getState !== 'function') {
            return Promise.resolve(fallback());
        }
        return Promise.resolve(window.core.getState('meta_details')).then(function (md) {
            var candidates = collectStreamCandidates(md).filter(function (c) { return usable(c.url); });
            if (sel && usable(sel.url)) {
                // Keep the user's own choice unless a strictly better-ranked candidate exists
                // (never silently downgrade a stream the user explicitly picked).
                var selCand = parseStreamCandidate(sel.name || '', sel.url, '', 'selected');
                selCand.index = -1;
                var ranked = rankStreamCandidates(candidates.concat([selCand]), prefs);
                var best = ranked[0];
                if (best === selCand) return { url: sel.url, name: sel.name || '' };
                return { url: best.url, name: best.name || '' };
            }
            var best2 = bestStreamCandidate(candidates, prefs);
            return best2 && best2.url ? { url: best2.url, name: best2.name || '' } : null;
        }).catch(function () { return fallback(); });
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
            return pickHandOffCandidate(sel).then(function (pick) { return { sel: sel, pick: pick }; });
        }).then(function (res) {
            handingOff = false;
            var sel = res.sel, pick = res.pick;
            if (!pick || !isDirectHttps(pick.url)) { clearErrorLayerHide(); return; }
            if (lastHandedUrl === pick.url) { clearErrorLayerHide(); return; }
            // Only hand off actual media files, not HLS manifests (web player handles HLS).
            if (isHls(pick.url)) { clearErrorLayerHide(); return; }
            var subtitles = ((sel && sel.subtitles) || []).slice(0, 20).map(function (s) {
                return { url: String(s.url || ''), lang: String(s.lang || ''), label: String(s.label || s.lang || '') };
            });
            var ok = bridge.playNative(pick.url, {
                title: (sel && (sel.title || sel.name)) || pick.name,
                startPositionMs: 0,
                subtitles: subtitles
            });
            if (ok) {
                lastHandedUrl = pick.url;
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
