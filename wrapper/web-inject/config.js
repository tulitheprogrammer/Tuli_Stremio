/*
 * Tuli Stremio runtime config — injected into the staged stremio-web bundle
 * (android/app/src/main/assets/web/tuli/config.js) at build time.
 * This file is NOT part of upstream stremio-web.
 *
 * Security note: everything here is read-only constants. No tokens, no
 * telemetry endpoints, no remote hosts other than the loopback streaming
 * server and Stremio's own addon/API origins that upstream stremio-web
 * already talks to.
 */
(function () {
    'use strict';

    var LOOPBACK_ORIGIN = 'http://127.0.0.1:11470';

    var TULI = {
        // Marker used by the Android WebView host to detect the injected bundle.
        injected: true,
        // Loopback streaming server (stremio-native/stream-server embedded JNI).
        streamingServerUrl: LOOPBACK_ORIGIN + '/',
        // Native bridge name exposed by Android (`TuliNative`).
        nativeBridgeName: 'TuliNative',
        // Loopback host/port allowlist used by bridge.js to recognise
        // stream URLs that can be handed to the native player.
        loopback: { host: '127.0.0.1', port: 11470, origin: LOOPBACK_ORIGIN },
        // Telemetry is disabled by construction.
        telemetry: false
    };

    window.__TULI__ = TULI;

    // Upstream stremio-web reads these globals only through its own appInfo /
    // platform shell; keep them harmless for the WebView environment.
    if (typeof window.shell === 'undefined') {
        // Minimal shell stub: stremio-web guards most calls with optional chaining,
        // but PlatformProvider expects the object to exist.
        window.shell = {
            state: {
                streamingServerUrl: TULI.streamingServerUrl,
                streamingServerUrls: [{ url: TULI.streamingServerUrl, isLocal: true }]
            },
            capabilities: {},
            on: function () { return function () {}; },
            off: function () {},
            send: function () {}
        };
    }

    // Seed the streaming server URL in the profile storage once, so the web UI
    // selects the loopback server without user interaction. Only done when the
    // user has no stored profile (never overwrite an existing one).
    try {
        var key = 'profile';
        if (!window.localStorage.getItem(key)) {
            // stremio-web will write its own profile on first run; the default
            // streamingServerUrl in its CONSTANTS is already 127.0.0.1:11470,
            // so we only record the selected URL for the settings screen.
            window.localStorage.setItem('tuli.streamingServerUrl', TULI.streamingServerUrl);
        }
    } catch (e) {
        /* localStorage may be unavailable before first navigation; harmless */
    }
})();
