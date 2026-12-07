(function () {
  'use strict';

  var sequence = 0, calls = new Map(), pressed = null;
  var reduced = window.matchMedia('(prefers-reduced-motion: reduce)');

  function request(op, args, done) {
    var id = String(++sequence);
    function settle(data, error) {
      if (!calls.delete(id)) return;
      clearTimeout(timer);
      done(data, error);
    }
    var timer = setTimeout(function () { settle(null, '请求超时，请重试'); }, 90000);
    calls.set(id, settle);
    try { window.TV.request(JSON.stringify({ id: id, op: op, args: args })); }
    catch (e) { setTimeout(function () { settle(null, '无法连接电视端服务'); }, 0); }
    return id;
  }

  window.GuanyingReply = function (reply) {
    var settle = reply && calls.get(reply.id);
    if (settle) settle(reply.data || {}, reply.ok ? '' : reply.error || '请求失败，请重试');
  };

  function motionSetting() {
    var disabled = reduced.matches;
    try { disabled = disabled || !window.TV.motionEnabled(); } catch (ignored) {}
    document.documentElement.classList.toggle('reduce-motion', disabled);
  }

  function reveal(node, side) {
    if (!node || !node.animate || document.hidden || reduced.matches || document.documentElement.classList.contains('reduce-motion')) return;
    if (node._revealAnim) {
      try { node._revealAnim.cancel(); } catch (ignored) {}
    }
    node._revealAnim = node.animate([{ opacity: .82, transform: side ? 'translateX(14px)' : 'translateY(10px)' },
      { opacity: 1, transform: 'none' }], { duration: 180, easing: 'cubic-bezier(.22, 1, .36, 1)' });
  }

  function release() {
    if (pressed) pressed.removeAttribute('data-press');
    pressed = null;
  }
  function press(node) {
    release();
    if (node && !node.disabled && node.getAttribute('aria-disabled') !== 'true') {
      pressed = node;
      node.setAttribute('data-press', '');
    }
  }
  function confirm(e) { return e.key === 'Enter' || e.keyCode === 13 || e.keyCode === 23 || e.keyCode === 66; }
  document.addEventListener('keydown', function (e) {
    if (!e.repeat && !e.isComposing && confirm(e)) press(e.target.closest('button'));
  }, true);
  document.addEventListener('keyup', function (e) { if (confirm(e)) release(); }, true);
  document.addEventListener('pointerdown', function (e) { press(e.target.closest('button')); }, true);
  ['pointerup', 'pointercancel', 'lostpointercapture'].forEach(function (type) { document.addEventListener(type, release, true); });
  window.addEventListener('blur', release);
  window.addEventListener('focus', motionSetting);
  document.addEventListener('visibilitychange', function () { release(); if (!document.hidden) motionSetting(); });
  reduced.addListener(motionSetting);
  motionSetting();
  window.TVProUI = { request: request, reveal: reveal, confirm: confirm, motionSetting: motionSetting };
})();
