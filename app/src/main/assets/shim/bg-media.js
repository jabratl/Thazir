/* MGB bg-media.js (0.0.488): Settings > Media > Background play for every site EXCEPT YouTube (yt-media.js does YouTube).
 * Registered at document start only while the switch is ON. When Home / screen off hides the page while a <video> or <audio> is playing, the page must not
 * learn about it (no visibilitychange, document.hidden stays false) and a pause that still follows is undone. Without this many players stop their own sound.
 * window.__mgbAway = 1 is set by the app at Activity.onPause (main frame only); frames and pages without it use "was playing when it went hidden".
 * Every part is in try/catch: a site change must never break the page. */
(function () {
  'use strict';
  try {
    if (window.__mgbBgInit) return;
    window.__mgbBgInit = 1;
    if (/(^|\.)(youtube\.com|youtube-nocookie\.com)$/i.test(location.hostname)) return;
    var D = Document.prototype;
    var oh = Object.getOwnPropertyDescriptor(D, 'hidden'), ov = Object.getOwnPropertyDescriptor(D, 'visibilityState');
    var hold = false, lastPlay = null, userPaused = false;
    function realHidden() { try { return oh && oh.get ? !!oh.get.call(document) : false; } catch (e) { return false; } }
    function def(k, g) { try { Object.defineProperty(document, k, { configurable: true, get: g }); } catch (e) { } }
    def('hidden', function () { return hold ? false : realHidden(); });
    def('visibilityState', function () { return hold ? 'visible' : (ov && ov.get ? ov.get.call(document) : 'visible'); });
    document.addEventListener('playing', function (e) {
      var m = e.target;
      if (m && m.tagName && /^(VIDEO|AUDIO)$/.test(m.tagName)) { lastPlay = m; userPaused = false; }
    }, true);
    function playing() { var m = lastPlay; return !!(m && m.isConnected && !m.paused && !m.ended); }
    function onVis(e) {
      try {
        if (realHidden()) {
          if (playing() || window.__mgbAway) { hold = true; e.stopImmediatePropagation(); }
        } else if (hold) { hold = false; }
      } catch (x) { }
    }
    window.addEventListener('visibilitychange', onVis, true);
    window.addEventListener('webkitvisibilitychange', onVis, true);
    function keep() {
      try {
        if (!hold || userPaused) return;
        var m = lastPlay; if (!m || m.ended || !m.paused || !m.isConnected) return;
        var p = m.play(); if (p && p.catch) p.catch(function () { });
      } catch (e) { }
    }
    document.addEventListener('pause', function (e) {
      try { if (hold && e.target === lastPlay && !e.target.ended) { setTimeout(keep, 50); setTimeout(keep, 600); } } catch (x) { }
    }, true);
    setInterval(keep, 2000);
    window.__mgbHold0 = function () { hold = false; }; // the app: back in front, or headphones unplugged = stop holding
    // 0.0.489: tell the app when sound plays (window.MGBMEDIA, added by the app to every tab), and take Play / Pause from the notification / lock screen buttons
    function anyPlaying() {
      try {
        var l = document.querySelectorAll('video,audio');
        for (var i = 0; i < l.length; i++) { var m = l[i]; if (!m.paused && !m.ended && m.readyState > 2) return true; }
      } catch (e) { }
      return false;
    }
    function report(p) { try { if (window.MGBMEDIA) window.MGBMEDIA.state(!!p, document.title || ''); } catch (e) { } }
    ['playing', 'pause', 'ended'].forEach(function (n) {
      document.addEventListener(n, function () { setTimeout(function () { report(anyPlaying()); }, 50); }, true);
    });
    setInterval(function () { if (anyPlaying()) report(true); }, 5000);
    window.__mgbCtl = function (c) {
      try {
        var m = lastPlay;
        if (!m || !m.isConnected) { var l = document.querySelectorAll('video,audio'); m = l.length ? l[0] : null; }
        if (!m) return;
        if (c === 'toggle') c = m.paused ? 'play' : 'pause';
        if (c === 'pause') { userPaused = true; m.pause(); }
        else if (c === 'play') { userPaused = false; var p = m.play(); if (p && p.catch) p.catch(function () { }); }
      } catch (e) { }
    };
  } catch (e) { }
})();
