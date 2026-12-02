(function () {
  'use strict';

  var ui = window.TVProUI, get = function (id) { return document.getElementById(id); };
  var state = {}, pending = '', failure = '', serial = 0, timer, canceling = false;
  var force = location.hash === '#check', initial = true;
  var actions = { check: 'updateCheck', download: 'updateDownload', cancel: 'updateCancel',
    install: 'updateInstall', permission: 'updatePermission' };

  function paint() {
    var s = state.state || 'idle', offer = state.available === true, transferring = s === 'downloading';
    if (!transferring) canceling = false;
    var checking = pending === 'updateCheck' || s === 'checking';
    get('installed').textContent = state.installedVersion ? '当前版本 ' + state.installedVersion : '';
    get('version').hidden = !offer;
    get('version').textContent = offer ? 'TVPro ' + state.version : '';
    get('notes').hidden = !offer || !state.notes;
    get('notes').textContent = offer ? state.notes : '';
    var status = get('state');
    var message = failure || (pending === 'updateInstall' ? '正在验证安装包…' : checking ? '正在检查正式版…' :
      state.message || '正在读取更新状态…');
    if (status.textContent !== message) status.textContent = message;
    var busy = !failure && (checking || pending === 'updateInstall' || !state.state);
    status.classList.toggle('busy', busy);
    status.setAttribute('aria-busy', String(busy));
    get('transfer').hidden = !transferring;
    var progress = Math.max(0, Math.min(100, Number(state.progress) || 0));
    get('progress').value = progress;
    get('percent').textContent = progress + '%';
    var action = checking ? '' : transferring ? 'cancel' : s === 'ready' && offer ?
      (state.needsPermission ? 'permission' : 'install') : offer ? 'download' : (state.state || failure ? 'check' : '');
    get('download').textContent = s === 'error' ? '重试下载' : '下载更新';
    get('check').textContent = s === 'error' || failure ? '重新检查' : '检查更新';
    var focused = document.activeElement;
    Object.keys(actions).forEach(function (id) {
      var button = get(id);
      button.hidden = id !== action;
      button.setAttribute('aria-disabled', String(!!pending || id === 'cancel' && canceling));
    });
    if (focused && focused.hidden || document.activeElement === document.body) get('close').focus();
    if (initial && state.state) {
      initial = false;
      if (!force && action && !pending) get(action).focus();
    }
  }

  function fetchState(op) {
    if (pending) return;
    clearTimeout(timer);
    var ticket = ++serial;
    if (op !== 'updateStatus') {
      failure = '';
      pending = op;
      if (op === 'updateCancel') canceling = true;
      paint();
    }
    ui.request(op, op === 'updateCheck' ? { force: true } : {}, function (data, error) {
      if (ticket !== serial) return;
      pending = '';
      if (error) {
        failure = error;
        canceling = false;
        if (op !== 'updateStatus') { paint(); fetchState('updateStatus'); return; }
      } else {
        state = data;
        if (force) {
          force = false;
          if (state.state !== 'downloading' && state.state !== 'checking' && state.state !== 'ready') {
            initial = false;
            fetchState('updateCheck');
            return;
          }
        }
      }
      paint();
      if (!error && (state.state === 'downloading' || state.state === 'checking') && !document.hidden) {
        timer = setTimeout(function () { fetchState('updateStatus'); }, 700);
      }
    });
  }

  Object.keys(actions).forEach(function (id) {
    get(id).onclick = function () {
      if (!this.hidden && this.getAttribute('aria-disabled') !== 'true') fetchState(actions[id]);
    };
  });
  get('close').onclick = function () { window.TV.closePanel(); };
  document.addEventListener('keydown', function (e) {
    var buttons = Array.prototype.filter.call(document.querySelectorAll('button'), function (node) { return !node.hidden; });
    if (ui.confirm(e)) {
      e.preventDefault();
      if (!e.repeat && buttons.indexOf(document.activeElement) >= 0) document.activeElement.click();
    } else if (e.key === 'Escape' || e.key === 'BrowserBack') {
      e.preventDefault(); if (!e.repeat) window.TV.closePanel();
    } else if (/^(Arrow)?(Left|Right|Up|Down)$/.test(e.key) || e.key === 'Tab') {
      e.preventDefault();
      var backwards = /Left|Up/.test(e.key) || e.shiftKey;
      var index = buttons.indexOf(document.activeElement) + (backwards ? -1 : 1);
      buttons[(index + buttons.length) % buttons.length].focus();
    }
  });
  window.GuanyingUpdateChanged = function () { fetchState('updateStatus'); };
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) clearTimeout(timer);
    else window.GuanyingUpdateChanged();
  });
  get('close').focus();
  ui.reveal(get('release-panel'));
  fetchState('updateStatus');
})();
