(function () {
  'use strict';

  var surface = document.getElementById('surface');
  var screen = document.getElementById('screen');
  var topbar = document.getElementById('topbar');
  var overlay = document.getElementById('overlay');
  var notice = document.getElementById('notice');
  var updateBadge = document.getElementById('update-badge');
  var playStatus = document.getElementById('play-status');
  var release = {}, autoChecked = false, updateRead = 0, updateTimer, releaseReturn;
  var revision = 0;
  var sourceRead = 0;
  var sourceRefreshPending = false;
  var sources = { active: '', list: [], enabled: [], status: 'idle', error: '' };
  var home = {};
  var shelf = {};
  var heroResume = { record: null, ticket: 0, settled: false };
  var theme = window.TVProTheme;
  var savedTheme = theme.current;
  var themeWrite = 0;
  var themeSaving = false;
  var suggestionSeq = 0;
  var rankGroup = { id: 'douban_rank', name: '豆瓣榜单', subs: [] };
  var tabs = { home: page('home'), category: page('category'), search: page('search'), more: page('more') };
  var libraryTabs = { keep: page('library'), history: page('library'), following: page('library') };
  libraryTabs.keep.section = 'keep';
  libraryTabs.history.section = 'history';
  libraryTabs.following.section = 'following';
  var heroState = { index: 0, preview: null, timer: 0, previewTimer: 0 };
  var SEARCH_HISTORY_KEY = 'tvpro_search_history_v1';
  var topLevelTabs = { home: true, category: true, search: true, more: true };
  var view = tabs.home;
  var stack = [];
  var painted = null;
  var modal = null;
  var changingSource = false;
  var openingPlay = null;
  var nativePending = null;
  var followPending = Object.create(null);
  var playedKey = '';
  var returningFromPlayer = false;
  var shelfTimer;
  var initialFocus = true;
  var noticeTimer;
  var focusIndex;
  var sidebarReturn = null;
  var topbarFallbackView = null;
  var lastInputAt = 0;
  var savingPlayback = false;
  var detailRun = null;
  var lineQualities = new WeakMap();
  function createPane(name) {
    var node = document.createElement('div');
    node.className = name === 'stage' ? 'screen-pane' : 'screen-pane pane-inactive';
    node.setAttribute('data-pane', name);
    if (name === 'stage') node.hidden = true;
    else node.setAttribute('aria-hidden', 'true');
    screen.appendChild(node);
    return node;
  }
  var panes = {
    home: createPane('home'),
    category: createPane('category'),
    search: createPane('search'),
    more: createPane('more'),
    stage: createPane('stage')
  };
  function paneFor(v) { return (v && panes[v.kind]) || panes.stage; }
  var featureGroups = [
    { label: '媒体工具', items: [
      { id: 'files', label: '本地文件', icon: 'M3 6h7l2 3h9v11H3z' },
      { id: 'cast', label: '投屏接收', icon: 'M3 9V4h18v15h-7 M3 15a5 5 0 0 1 5 5 M3 11a9 9 0 0 1 9 9 M3 19v1h1' },
      { id: 'push', label: '链接推送', icon: 'M10 14l4-4 M8 15l-1 1a3 3 0 0 1-4-4l4-4a3 3 0 0 1 4 0 M13 16a3 3 0 0 0 4 0l4-4a3 3 0 0 0-4-4l-1 1' }
    ] },
    { label: '偏好与管理', items: [
      { id: 'sites', label: '当前站点', icon: 'M3 5h18v14H3z M3 9h18 M7 13h3m3 0h4' },
      { id: 'settings', label: '设置中心', icon: 'M3 6h5m5 0h8 M3 12h11m5 0h2 M3 18h2m5 0h11 M8 3v6 M16 9v6 M7 15v6' },
      { id: 'live-sources', label: '直播源管理', icon: 'M3 5h18v13H3z M8 21h8 M10 9l5 3-5 3z' },
      { id: 'appearance', label: '外观与主题', icon: 'M12 3a9 9 0 1 0 0 18 2.5 2.5 0 0 0 2.5-2.5c0-.6-.2-1.1-.6-1.5-.4-.4-.6-.9-.6-1.5a2 2 0 0 1 2-2h2.2A3.5 3.5 0 0 0 21 10a7 7 0 0 0-9-7z' },
      { id: 'updates', label: '检查更新', icon: 'M12 3v12 M7 10l5 5 5-5 M5 19h14' }
    ] }
  ];
  var sourceScoped = { home: true, category: true, search: true, detail: true, shelf: true, follow: true, play: true,
    detailStart: true, folder: true };

  function str(value) {
    return typeof value === 'string' || typeof value === 'number' ? String(value) : '';
  }

  function array(value) { return Array.isArray(value) ? value : []; }
  function textValue(value) { return Array.isArray(value) ? value.map(str).filter(Boolean).join(' · ') : str(value); }

  function request(op, args, done) {
    if (sourceScoped[op] && sources.active) args.source = sources.active;
    return window.TVProUI.request(op, args, done);
  }

  function el(tag, cls, value) {
    var node = document.createElement(tag);
    if (cls) node.className = cls;
    if (value !== undefined) node.textContent = value;
    return node;
  }

  function append(parent, tag, cls, value) {
    var node = el(tag, cls, value);
    parent.appendChild(node);
    return node;
  }

  function button(parent, key, title, cls, action) {
    var node = append(parent, 'button', cls, title);
    node.type = 'button';
    node.setAttribute('data-key', key);
    node.onclick = action;
    return node;
  }

  function row(parent, cls, tag) {
    var node = append(parent, tag || 'div', cls);
    node.setAttribute('data-row', '');
    return node;
  }

  function focusedSlice(items, limit, pinned, index) {
    var visible = items.slice(0, limit);
    if (pinned && visible[index] !== pinned) {
      visible = visible.filter(function (item) { return item !== pinned; });
      visible.splice(Math.min(index, visible.length), 0, pinned);
      visible.length = Math.min(visible.length, limit);
    }
    return visible;
  }

  function orderButtons(parent, ordered, focused) {
    // Re-inserting the focused button blurs it in WebView. Move its siblings instead.
    var anchor = null;
    for (var i = ordered.length - 1; i >= 0; i--) {
      var node = ordered[i];
      if (node !== focused && node.nextSibling !== anchor) { parent.insertBefore(node, anchor); focusIndex = null; }
      anchor = node;
    }
  }

  function scrolling(node, name, axis) {
    node.setAttribute('data-scroll', name);
    node.setAttribute('data-axis', axis);
    return node;
  }

  function selectMark(node, selected) {
    var value = selected ? 'true' : 'false';
    if (node.getAttribute('aria-pressed') !== value) node.setAttribute('aria-pressed', value);
  }
  function nameOf(item) { return str(item && item.title) || '未命名影片'; }

  function sourceName(id) {
    for (var i = 0; i < sources.list.length; i++) {
      if (str(sources.list[i].id) === id) return str(sources.list[i].name) || id;
    }
    return id;
  }

  function hasSource(id) {
    return sources.list.some(function (src) { return str(src.id) === id; });
  }

  function itemKey(item) {
    return JSON.stringify([str(item.source) || sources.active, str(item.site), str(item.id)]);
  }

  function valid(item) { return item && str(item.site) && str(item.id); }

  function lastPlaybackKey(item) {
    var source = str(item.lastSource), site = str(item.lastSite), id = str(item.lastId);
    return source && site && id ? JSON.stringify([source, site, id]) : '';
  }

  function sameWork(a, b) {
    if (a.historyWorkKey && b.historyWorkKey) return a.historyWorkKey === b.historyWorkKey;
    var keyA = itemKey(a), keyB = itemKey(b), lastA = lastPlaybackKey(a), lastB = lastPlaybackKey(b);
    return keyA === keyB || a.workKey && a.workKey === b.workKey ||
      lastA === keyB || lastB === keyA || lastA && lastA === lastB;
  }

  function unique(items, seen) {
    seen = seen || Object.create(null);
    return array(items).filter(function (item) {
      if (!valid(item)) return false;
      var key = itemKey(item);
      if (seen[key]) return false;
      seen[key] = true;
      return true;
    });
  }

  function info(values) {
    var seen = Object.create(null);
    return values.map(textValue).filter(function (v) {
      if (!v || seen[v] || /^评分\s*[：:]\s*0(?:\.0+)?\s*$/.test(v)) return false;
      seen[v] = true;
      return true;
    }).join(' · ');
  }

  function webUrl(value) {
    var url = str(value).trim();
    if (!/^https?:\/\/[^\s]+$/i.test(url)) return '';
    try { return new URL(url).hostname ? url : ''; } catch (e) { return ''; }
  }

  function image(parent, options, eager, onload) {
    var urls = options.map(webUrl).filter(function (url, i, all) { return url && all.indexOf(url) === i; });
    if (!urls.length) return;
    var img = append(parent, 'img');
    img.alt = '';
    img.draggable = false;
    img.decoding = 'async';
    img.setAttribute('loading', eager ? 'eager' : 'lazy');
    img.setAttribute('fetchpriority', eager ? 'high' : 'low');
    img.setAttribute('referrerpolicy', 'no-referrer');
    var index = 0;
    var handled = false;
    function notifyLoad() {
      if (handled || !onload) return;
      handled = true;
      onload(img);
    }
    img.onerror = function () {
      handled = false;
      if (++index < urls.length) img.src = urls[index];
      else img.remove();
    };
    if (onload) img.onload = notifyLoad;
    img.src = urls[0];
    if (onload && img.complete && img.naturalWidth > 0) notifyLoad();
    return img;
  }

  function backdrop(parent, item, detail, animate) {
    var frame = append(parent, 'div', 'backdrop' + (animate ? ' hero-enter' : ''));
    frame.setAttribute('aria-hidden', 'true');
    var d = detail || {};
    var wide = d.backdrop || item.backdrop;
    var poster = item.artworkFallback || d.artworkFallback;
    var candidates = [wide, d.artworkHero || item.artworkHero, poster, d.poster, item.poster];
    var art = image(frame, candidates, true, function (img) {
      var portrait = img.naturalWidth < 960 || img.naturalWidth < img.naturalHeight * 1.25;
      frame.classList.toggle('portrait', portrait);
      if (portrait && !frame.querySelector('.ambient-bg')) {
        var bg = document.createElement('canvas');
        bg.className = 'ambient-bg';
        bg.width = 24;
        bg.height = 14;
        try {
          var ctx = bg.getContext('2d');
          if (ctx) {
            ctx.imageSmoothingEnabled = true;
            ctx.drawImage(img, 0, 0, 24, 14);
          }
          frame.insertBefore(bg, frame.firstChild);
        } catch (ignored) {}
      }
    });
    if (art) art.className = 'hero-art';
    return frame;
  }

  function episodeBadge(value) {
    var s = str(value).trim();
    if (!s || /\d{6,}|\d{4}[-/.]\d|期$|^(?:HD|BD|DVD|4K|1080P|720P|正片|预告)/i.test(s)) return '';
    var m = s.match(/^全\s*0*(\d{1,4})\s*集$/) || s.match(/^0*(\d{1,4})\s*集全$/);
    if (m && +m[1] > 0 && +m[1] <= 2000) return '全 ' + (+m[1]) + ' 集';
    m = s.match(/^(?:更新至|更至|连载至)\s*第?\s*0*(\d{1,4})\s*集$/);
    if (m && +m[1] > 0 && +m[1] <= 2000) return '更新至第 ' + (+m[1]) + ' 集';
    return /^(?:已完结|完结|全集完结)$/.test(s) ? '已完结' : '';
  }

  function scoreBadge(item) {
    var raw = str(item && item.remarks).trim();
    var m = raw.match(/^(?:(?:豆瓣|评分)[：:\s]*)?([1-9](?:\.\d)?|10(?:\.0)?)\s*分?$/);
    if (m) return { text: m[1], usedRemarks: true };
    var meta = textValue(item && item.meta);
    m = meta.match(/(?:^|[·\s])(?:豆瓣|评分)[：:\s]*([1-9](?:\.\d)?|10(?:\.0)?)\s*分?(?=$|[·\s])/);
    if (m) return { text: m[1], usedRemarks: false };
    return null;
  }

  function renderMetaPills(container, values) {
    var seen = Object.create(null);
    var tokens = [];
    values.forEach(function (entry) {
      textValue(entry).split(/\s*[·•]\s*/).forEach(function (part) {
        var v = part.trim();
        if (!v || seen[v] || /^评分\s*[：:]\s*0(?:\.0+)?\s*$/.test(v)) return;
        seen[v] = true;
        tokens.push(v);
      });
    });
    var sig = JSON.stringify(tokens);
    if (container.metaSig === sig) return;
    container.metaSig = sig;
    container.textContent = '';
    tokens.slice(0, 8).forEach(function (token) {
      append(container, 'span', 'meta-pill', token);
    });
    container.hidden = !tokens.length;
  }

  function toast(message) {
    clearTimeout(noticeTimer);
    notice.textContent = message;
    notice.hidden = false;
    noticeTimer = setTimeout(function () { notice.hidden = true; }, 3500);
  }

  function busy(node, active) {
    ariaBusy(node, active);
    node.classList.toggle('busy', active);
    return node;
  }

  function ariaBusy(node, active) {
    var value = active ? 'true' : 'false';
    if (node.getAttribute('aria-busy') !== value) node.setAttribute('aria-busy', value);
  }

  function stateBlock(parent, title, message, loading) {
    var box = append(parent, 'section', 'state');
    box.setAttribute('role', 'status');
    if (loading) busy(box, true);
    if (title) append(box, 'h2', '', title);
    if (message) append(box, 'p', '', message);
    return box;
  }

  function card(parent, item, zone, wide, eager) {
    var identity = itemKey(item);
    var node = button(parent, zone + ':' + identity, '', 'card' + (wide ? ' landscape' : '') +
      (item.available === false ? ' unavailable' : ''), function () {
        if ((zone === 'watch' || (zone === 'history' && item.state === 'partial')) && item.available !== false &&
          str(item.source) === sources.active && sources.enabled.indexOf(str(item.lastSource || item.source)) >= 0) {
          play(item);
        } else openDetail(item);
      });
    node.setAttribute('data-item', identity);
    node.setAttribute('data-zone', zone);
    node.itemData = item;
    var art = append(node, 'span', 'art');
    var title = nameOf(item);
    var placeholder = append(art, 'span', 'placeholder', title);
    placeholder.setAttribute('aria-hidden', 'true');
    image(art, [wide && item.backdrop, wide && item.artworkThumb, item.artworkFallback, item.poster], eager, function (img) {
      placeholder.hidden = true;
      if (wide) img.classList.toggle('portrait', img.naturalHeight > img.naturalWidth);
    });
    var score = null, badge = '', usedRemarks = false;
    if (item.state === 'new') badge = '有新集';
    else if (item.folder === true) badge = '文件夹';
    else {
      score = scoreBadge(item);
      if (score) usedRemarks = score.usedRemarks;
      else if (item.group !== 'movie') {
        badge = episodeBadge(item.remarks);
        if (badge) usedRemarks = true;
      }
    }
    if (score) {
      var badgeNode = append(art, 'span', 'badge badge-score');
      append(badgeNode, 'span', 'badge-star', '★').setAttribute('aria-hidden', 'true');
      append(badgeNode, 'span', '', score.text);
    } else if (badge) {
      append(art, 'span', 'badge' + (item.state === 'new' ? ' new' : ''), badge);
    }
    if (zone === 'category' && view.group && view.group.id === rankGroup.id && Number.isSafeInteger(item.rank) && item.rank > 0) {
      append(art, 'span', 'badge rank', '第 ' + item.rank + ' 名');
    }
    var progress = Math.max(0, Math.min(Number(item.progress) || 0, 100));
    if (item.state === 'partial' && progress > 0) {
      append(append(art, 'span', 'progress'), 'b').style.width = progress + '%';
    }
    append(node, 'span', 'card-title', title);
    var site = zone === 'search' ? (item.siteName || item.site) : '';
    var subtitle = item.label || info([item.meta, !usedRemarks ? item.remarks : '', site]);
    append(node, 'span', 'card-meta', textValue(subtitle));
    return node;
  }

  function cardSig(item, zone, wide) {
    return [
      zone, wide ? '1' : '0', itemKey(item), nameOf(item),
      wide ? str(item.backdrop) : '', wide ? str(item.artworkThumb) : '',
      str(item.artworkFallback), str(item.poster), str(item.remarks),
      textValue(item.meta), str(item.state), str(item.progress),
      item.available === false ? '0' : '1', item.folder === true ? '1' : '0',
      str(item.rank), str(item.label), str(item.siteName), str(item.site),
      str(item.lastSource), str(item.source)
    ].join('\u001f');
  }

  function collection(parent, title, items, zone, wide, eager) {
    var section = parent.querySelector('[data-shelf="' + zone + '"]');
    if (!section && !items.length) return;
    if (!section) {
      section = append(parent, 'section', 'shelf');
      section.setAttribute('data-shelf', zone);
      append(append(section, 'div', 'section-head'), 'h2', '', title);
      scrolling(row(section, 'cards rail'), zone, 'x');
    }
    section.hidden = !items.length;
    var rail = section.lastChild;
    var existing = new Map();
    Array.prototype.forEach.call(rail.children, function (node) { existing.set(node.getAttribute('data-item'), node); });
    if (!existing.size && items.length) {
      var frag = document.createDocumentFragment();
      items.forEach(function (item, index) {
        var node = card(frag, item, zone, wide, eager && index < (wide ? 4 : 5));
        node.cardSignature = cardSig(item, zone, wide);
      });
      rail.appendChild(frag);
      return section;
    }
    items.forEach(function (item, index) {
      var id = itemKey(item);
      var node = existing.get(id);
      var signature = cardSig(item, zone, wide);
      if (!node || node.cardSignature !== signature) {
        if (node) node.remove();
        node = card(rail, item, zone, wide, eager && index < (wide ? 4 : 5));
        node.cardSignature = signature;
      }
      if (rail.children[index] !== node) rail.insertBefore(node, rail.children[index] || null);
      existing.delete(id);
    });
    existing.forEach(function (node) { node.remove(); });
    return section;
  }

  function page(kind, item) {
    return { kind: kind, item: item || null, origin: '', draft: '', query: '', version: -1,
      ticket: 0, focus: null, scroll: Object.create(null) };
  }

  function resetResources() {
    home = { status: 'idle', error: '', items: [], groups: [], feature: null, detail: null, featureStatus: 'idle' };
    shelf = { status: 'idle', error: '', watch: [], following: [] };
    heroState.index = 0;
    heroState.preview = null;
    clearHeroTimer();
    playedKey = '';
    returningFromPlayer = false;
    Object.keys(panes).forEach(function (name) { panes[name].textContent = ''; });
  }

  function prepare(v) {
    if (v.version === revision) return;
    v.version = revision;
    if (v.kind === 'more') return;
    if (v.kind === 'search') cancelSuggestions(v);
    v.ticket++;
    v.status = 'idle';
    v.dirty = false;
    v.error = '';
    v.items = [];
    v.discovery = null;
    v.localLines = [];
    v.line = null;
    v.episodeKey = '';
    v.episodeName = '';
    v.folder = null;
    v.ui = null;
    v.lastPlayedLine = '';
    v.playedEpisode = v.loginPrompt = v.review = v.supplement = v.folderTarget = null;
    v.resumingItem = v.userSelected = v.seekLineFocus = false;
    v.switchFrom = null;
    v.pendingLogin = null;
    v.playError = v.pendingLine = v.lineReturnKey = '';
    v.expanded = false;
    v.lineFilter = v.lineKind = v.lineQuality = 'all';
    v.visibleLines = 24;
    v.group = v.wantRank ? rankGroup : null;
    v.wantRank = false;
    v.sub = null;
    v.page = 0;
    v.more = false;
    v.fetchedAt = null;
    v.unavailable = false;
    v.data = null;
    v.focus = null;
    v.scroll = Object.create(null);
  }

  function routeIndex(detail) {
    var routes = array(detail.routes);
    var target = Number(detail.targetRoute);
    if (routes[target] && array(routes[target].episodes).length) return target;
    for (var i = 0; i < routes.length; i++) if (array(routes[i].episodes).length) return i;
    return -1;
  }

  function episodeIndex(detail, route) {
    var line = array(detail.routes)[route];
    var index = Number(detail.targetEpisode);
    return line && route === Number(detail.targetRoute) && line.episodes[index] ? index : 0;
  }

  function playTitle(detail, route, episode) {
    if (route === Number(detail.targetRoute) && episode === Number(detail.targetEpisode) && detail.playLabel) {
      return str(detail.playLabel);
    }
    var episodes = array(detail.routes[route].episodes);
    return episodes.length > 1 && str(episodes[episode].name) ? '播放 ' + str(episodes[episode].name) : '播放';
  }

  function readHome() {
    var resource = home;
    resource.status = 'loading';
    request('home', {}, function (data, error) {
      if (resource !== home) return;
      resource.status = error ? 'error' : 'ready';
      resource.error = error;
      if (!error) {
        resource.items = unique(data.items);
        resource.groups = array(data.groups);
        resource.feature = resource.items.filter(function (item) { return webUrl(item.backdrop); })[0] ||
          resource.items.filter(function (item) { return webUrl(item.poster); })[0] || resource.items[0];
      }
      if (view.kind === 'home' || view.kind === 'category') {
        show(initialFocus && view.kind === 'home' ? 'feature-main' : '');
      }
    });
  }

  function readHero() {
    var ticket = ++heroResume.ticket;
    request('heroResume', {}, function (data, error) {
      if (ticket !== heroResume.ticket) return;
      var changed = !heroResume.settled;
      heroResume.settled = true;
      if (!error) {
        var item = data && data.item;
        heroResume.record = valid(item) && str(data.resumeKey) ? data : null;
        var display = heroResume.record ? { identity: itemKey(item), workKey: str(item.historyWorkKey || item.workKey), title: nameOf(item),
          episode: str(data.episodeLabel), next: data.next === true, percent: data.next !== true && Number.isFinite(data.progress) ?
            Math.max(0, Math.min(100, Math.round(data.progress))) : null,
          artwork: [item.backdrop, item.artworkHero, item.artworkFallback, item.poster] } : null;
        var signature = JSON.stringify(display);
        changed = changed || signature !== heroResume.signature;
        if (changed && display) {
          heroState.index = 0;
          heroState.preview = null;
        }
        heroResume.display = display;
        heroResume.signature = signature;
      }
      if (changed && view.kind === 'home') show(initialFocus ? 'feature-main' : '');
    });
  }

  function currentResume(identity) {
    return heroResume.display && heroResume.display.identity === identity ? heroResume.record : null;
  }

  function openResumeDetail(record, key) {
    openDetail(record.item, { key: key, label: key === str(record.episodeKey) ? str(record.episodeLabel) : '' });
  }

  function resumeFromHero(identity) {
    var record = currentResume(identity);
    if (!record || openingPlay || nativePending || changingSource) return;
    requestPlay('resumeHero', record.item, { resumeKey: record.resumeKey }, function (data, error) {
      if (!error && data.opened === true && !data.fallback) return;
      if (view !== tabs.home || modal) return;
      openResumeDetail(record, str(data && data.episodeKey) || str(record.episodeKey));
      toast(error || '原线路暂时无法续播，请在详情选择同集线路');
    });
  }

  function finishOpening(cancel) {
    if (!openingPlay) return;
    if (cancel) {
      window.TV.cancelPresentation(openingPlay.id);
      playedKey = '';
    }
    if (openingPlay.button) openingPlay.button.removeAttribute('aria-busy');
    openingPlay = null;
    playStatus.hidden = true;
  }

  window.GuanyingPlayCancelled = function (id) {
    if (openingPlay && openingPlay.id === id) finishOpening(true);
  };

  function requestPlay(op, item, args, done) {
    var trigger = document.activeElement;
    var flight = openingPlay = { key: trigger.getAttribute('data-key'), button: trigger.closest('button') };
    if (flight.button) ariaBusy(flight.button, true);
    playedKey = itemKey(item);
    clearTimeout(noticeTimer);
    notice.hidden = true;
    playStatus.hidden = false;
    var seekView = view, seek = view.returnSeek;
    if (view.kind === 'detail' && seek && itemKey(view.item) === itemKey(item)) {
      args.seekKey = seek.key;
      args.seekPositionMs = seek.positionMs;
    }
    args.returnItem = { source: str(item.source) || sources.active, site: str(item.site), id: str(item.id),
      title: nameOf(item), meta: textValue(item.meta), group: str(item.group) };
    flight.id = request(op, args, function (data, error) {
      if (openingPlay !== flight) return;
      if (error || !(data.playing || data.opened)) finishOpening(true);
      else if (seekView.returnSeek === seek) seekView.returnSeek = null;
      done(data, error);
    });
  }

  function isIndexOnlyFeature(item) {
    if (!item) return true;
    return str(item.site).toLowerCase() === 'douban' || str(item.id).indexOf('msearch:') === 0;
  }

  function readFeature() {
    var resource = home;
    var item = resource.feature;
    if (isIndexOnlyFeature(item)) {
      resource.featureStatus = 'ready';
      return;
    }
    resource.featureStatus = 'loading';
    request('detail', { site: str(item.site), id: str(item.id) }, function (data, error) {
      if (resource !== home) return;
      resource.featureStatus = error ? 'error' : 'ready';
      if (!error) resource.detail = data;
      if (view.kind === 'home') show();
    });
  }

  function readShelf() {
    var resource = shelf;
    if (resource.busy) return;
    resource.busy = true;
    resource.dirty = false;
    if (resource.status !== 'ready') resource.status = 'loading';
    request('shelf', {}, function (data, error) {
      if (resource !== shelf) return;
      resource.busy = false;
      var oldError = resource.error;
      resource.status = error ? 'error' : 'ready';
      resource.error = error;
      var changed = oldError !== error;
      if (!error) {
        var seen = Object.create(null);
        var watch = unique(data.watch, seen);
        var following = unique(data.following, seen);
        var signature = JSON.stringify([watch, following]);
        if (signature !== resource.signature) {
          changed = true;
          resource.watch = watch;
          resource.following = following;
          resource.signature = signature;
        }
      }
      var returned = returningFromPlayer;
      returningFromPlayer = false;
      if (changed || returned) reflectShelf(changed, returned);
      if (returned) playedKey = '';
      if (resource.dirty) scheduleShelf();
    });
  }

  function tracked(item) {
    if (!item) return null;
    var items = shelf.watch.concat(shelf.following);
    for (var i = 0; i < items.length; i++) if (sameWork(items[i], item)) return items[i];
    return null;
  }

  function reflectShelf(changed, returned) {
    var record = tracked(home.feature);
    if (record && home.detail && itemKey(record) === itemKey(home.feature)) {
      home.detail.targetRoute = record.targetRoute;
      home.detail.targetEpisode = record.targetEpisode;
      home.detail.playLabel = record.playLabel;
    }
    if (view.kind === 'home' && (changed || returned)) show();
    if (view.kind === 'detail' && view.data) {
      record = tracked(view.item);
      if (record) view.data.followed = !!record.followed;
      if (returned && playedKey === itemKey(view.item)) readDetail(view, true);
      else if (changed) updateDetailHead(view);
    }
  }

  function scheduleShelf() {
    shelf.dirty = true;
    if (shelfTimer) return;
    shelfTimer = setTimeout(function () {
      shelfTimer = null;
      if (sources.status === 'ready' && !shelf.busy && (view.kind === 'home' || view.kind === 'detail')) readShelf();
    }, 180);
  }

  function readDetail(v, returned) {
    var input = lastInputAt;
    v.status = 'loading';
    var ticket = ++v.ticket;
    var version = revision;
    request('detail', { origin: v.origin, site: str(v.item.site), id: str(v.item.id) }, function (data, error) {
      if (version !== revision || v.ticket !== ticket) return;
      v.status = error ? 'error' : 'ready';
      v.error = error;
      if (!error) {
        v.data = data;
        prepareLocalLines(v);
        if (returned && !v.resumeTarget && input === lastInputAt && data.lastEpisodeKey) {
          v.resumingItem = true;
        }
      }
      if (view === v) show();
    });
  }

  function listPage(v, appendPage) {
    if (v.status === 'loading' || (appendPage && (!v.more || !v.page))) return;
    var ticket = ++v.ticket;
    var version = revision;
    var source = sources.active;
    var number = appendPage ? v.page + 1 : 1;
    var args;
    if (v.kind === 'search') args = { query: v.query, page: number };
    else if (v.kind === 'folder') args = { site: str(v.item.site), id: str(v.item.id), page: number };
    else args = { group: v.group.id, sub: v.sub ? v.sub.id : '', page: number };
    v.retrying = v.status === 'error';
    if (v.kind === 'category' && v.retrying) args.refresh = true;
    v.status = 'loading';
    v.error = '';
    if (!appendPage) {
      v.items = [];
      v.page = 0;
      v.more = false;
      v.fetchedAt = null;
      v.stale = v.unavailable = false;
    }
    request(v.kind, args, function (data, error) {
      if (version !== revision || ticket !== v.ticket || source !== sources.active || number !== v.page + 1) return;
      if (v.kind === 'category' && (!v.group || v.group.id !== args.group || (v.sub ? v.sub.id : '') !== args.sub)) return;
      if (v.kind === 'search' && v.query !== args.query) return;
      if (!error && appendPage && v.items.length && data.unavailable === true) error = '当前片单暂时无法提供下一页';
      v.status = error ? 'error' : 'ready';
      v.error = error;
      var preferred = '';
      if (!error) {
        var before = v.items.length;
        var incoming = array(data.items);
        v.items = unique(v.items.concat(incoming));
        if (v.kind === 'search') v.items = catalogWorks(v.items);
        v.page = number;
        var added = v.items.length > before;
        v.unavailable = data.unavailable === true;
        v.more = !v.unavailable && !!data.more && (!appendPage || added);
        v.fetchedAt = data.fetchedAt;
        v.stale = data.stale === true;
        if (view === v && (appendPage || v.retrying) && v.items.length &&
          document.activeElement.getAttribute('data-key') === 'more') {
          preferred = v.kind + ':' + itemKey(v.items[added ? before : v.items.length - 1]);
        }
        if (v.kind === 'folder' && !appendPage && !v.interacted && added) {
          preferred = 'folder:' + itemKey(v.items[0]);
        }
      }
      if (view === v) show(preferred);
    });
  }

  function demand(v) {
    if (v.kind === 'settings' && v.status === 'idle') readSettings(v);
    if (v.kind === 'settings' && v.section === 'live' && !v.liveStatus) readLiveSources(v);
    if (v.kind === 'cast' && v.status === 'idle') readCast(v);
    if (sources.status !== 'ready') return;
    if (v.kind === 'home' && (shelf.status === 'idle' || shelf.dirty)) readShelf();
    if (!sources.active) return;
    if ((v.kind === 'home' || v.kind === 'category') && home.status === 'idle') readHome();
    if (v.kind === 'home' && heroResume.settled && !heroResume.record && home.feature && home.featureStatus === 'idle') {
      if (isIndexOnlyFeature(home.feature)) home.featureStatus = 'ready';
      else readFeature();
    }
    if (v.kind === 'category' && home.status === 'ready' && v.status === 'idle') {
      if (!v.group || v.group === rankGroup) {
        var provided = home.groups.find(function (group) { return group.id === rankGroup.id; });
        v.group = (v.group === rankGroup ? provided : home.groups[0]) || rankGroup;
        v.sub = array(v.group.subs)[0] || null;
      }
      if (v.group !== rankGroup && !v.group.unavailable) listPage(v, false);
    }
    if (v.kind === 'search' && v.query && v.status === 'idle') {
      listPage(v, false);
    }
    if (v.kind === 'folder' && v.origin === sources.active && v.status === 'idle') listPage(v, false);
    if (v.kind === 'detail') {
      if (v.status === 'idle') readDetail(v);
      if (!v.discovery) startDiscovery(v);
    }
    if (v.kind === 'library' && v.status === 'idle') readLibrary(v);
  }

  function readSources() {
    var token = ++sourceRead;
    sources.status = 'loading';
    request('sources', {}, function (data, error) {
      if (token !== sourceRead) return;
      if (error) {
        sources.status = 'error';
        sources.error = error;
      } else {
        applySources(data);
      }
      show();
      if (modal && (modal.mode === 'list' || modal.mode === 'playback')) drawDrawer();
    });
  }

  function applySources(data) {
    var active = str(data.active);
    if (sourceRefreshPending || active !== sources.active) {
      stopDiscovery();
      if (sources.active || sourceRefreshPending) {
        revision++;
        resetResources();
      }
      sourceRefreshPending = false;
    }
    if (detailRun && JSON.stringify(sources.enabled) !== JSON.stringify(array(data.enabledPlayback))) stopDiscovery();
    sources = { active: active, list: array(data.sources), enabled: array(data.enabledPlayback).map(str), status: 'ready', error: '' };
  }

  function chooseSource(op, args, fromDrawer) {
    if (changingSource || nativePending || savingPlayback) return;
    changingSource = true;
    ++sourceRead;
    if (fromDrawer) {
      modal.error = '';
      drawDrawer('source-submit');
    } else {
      show();
    }
    request(op, args, function (data, error) {
      changingSource = false;
      if (error) {
        if (modal && fromDrawer) {
          modal.error = error;
          drawDrawer();
        } else {
          toast(error);
          show();
        }
        if (sources.status === 'loading') readSources();
        return;
      }
      if (view.kind === 'category' && view.group && view.group.id === rankGroup.id && data.active !== sources.active) view.wantRank = true;
      applySources(data);
      var returnKey = modal && fromDrawer ? modal.returnKey : '';
      if (modal && fromDrawer) closeDrawer();
      if (!fromDrawer && view.kind === 'detail' && view.origin === sources.active) view.interacted = false;
      show(returnKey);
    });
  }

  function play(item, detail, route, episode) {
    if (openingPlay || nativePending || changingSource) return;
    if (detail && (!array(detail.routes)[route] || !array(detail.routes[route].episodes)[episode])) return;
    var origin = view;
    var version = revision;
    requestPlay('play', item, { site: str(item.site), id: str(item.id), route: route, episode: episode, resume: !detail }, function (data, error) {
      if (error) {
        playedKey = '';
        if (view === origin && version === revision && view.kind !== 'detail' && !modal) openDetail(item);
        if (view === origin && version === revision && view.kind === 'detail') { view.playError = error; renderDiscovery(view); }
        toast(error);
      }
    });
  }

  function setFollow(v, remove) {
    var args = { origin: v.origin, site: str(v.item.site), id: str(v.item.id) };
    var key = JSON.stringify([v.origin, args.site, args.id]);
    if (followPending[key]) return;
    followPending[key] = true;
    request(remove ? 'unfollow' : 'follow', args, function (data, error) {
      delete followPending[key];
      if (error) {
        if (view === v) toast(error);
        return;
      }
      v.item.followed = !!data.followed;
      if (v.data) v.data.followed = !!data.followed;
      if (home.feature && home.detail && itemKey(home.feature) === key) home.detail.followed = !!data.followed;
      if (libraryTabs.following) libraryTabs.following.dirty = true;
      scheduleShelf();
      if (view === v || view.kind === 'home') show();
      if (view === v) toast(data.followed ? '已加入追剧' : '已取消追剧');
    });
  }

  function actionPlay(parent, key, label, action) {
    var node = button(parent, key, '', 'pill primary', action);
    node.setAttribute('data-role', 'playback');
    append(node, 'span', 'play-mark').setAttribute('aria-hidden', 'true');
    append(node, 'span', 'single-line', label);
    return node;
  }

  function sourceAction(parent) {
    var node = button(parent, 'choose-source', '片单设置', 'pill', openDrawer);
    node.setAttribute('aria-haspopup', 'dialog');
    return node;
  }

  function unavailableSource(parent) {
    var error = sources.status === 'error';
    var loading = sources.status === 'loading' || sources.status === 'idle';
    var box = stateBlock(parent, loading ? '正在读取片源' : error ? '片源暂时无法读取' : '选择一个片源开始观影', error ? sources.error : '', loading);
    if (loading) return;
    var actions = row(box, 'actions');
    if (error) button(actions, 'retry-sources', '重试', 'pill primary', function () { readSources(); show(); });
    sourceAction(actions);
  }

  function heroSlides() {
    var slides = [];
    if (heroResume.record && heroResume.display) {
      slides.push({ kind: 'resume', record: heroResume.record, display: heroResume.display, item: heroResume.record.item });
    }
    var rec = array(home.items).filter(valid);
    for (var i = 0; i < rec.length && slides.length < 6; i++) {
      var candidate = rec[i];
      if (slides.some(function (s) { return s.item && sameWork(s.item, candidate); })) continue;
      slides.push({ kind: 'item', item: candidate });
    }
    return slides;
  }

  function clearHeroTimer() {
    if (heroState.timer) { clearInterval(heroState.timer); heroState.timer = 0; }
  }

  function syncHeroTimer() {
    clearHeroTimer();
    if (heroResume.record && heroState.index === 0) return;
    var slides = heroSlides();
    if (view !== tabs.home || modal || document.hidden || heroState.preview || slides.length <= 1) return;
    heroState.timer = setInterval(function () {
      var currentSlides = heroSlides();
      if (view !== tabs.home || modal || document.hidden || heroState.preview || currentSlides.length <= 1) return;
      if (screen.scrollTop > 120) return;
      var shelvesNode = panes.home.querySelector('.shelves');
      if (shelvesNode && shelvesNode.contains(document.activeElement)) return;
      heroState.index = (heroState.index + 1) % currentSlides.length;
      renderHome();
    }, 6800);
  }

  function advanceHeroSlide() {
    var slides = heroSlides();
    heroState.preview = null;
    if (slides.length > 1) heroState.index = (heroState.index + 1) % slides.length;
    renderHome();
    focusKey('feature-next');
    syncHeroTimer();
  }

  function renderHeroDots(feature, count, activeIdx) {
    if (count <= 1) return null;
    var dots = append(feature, 'div', 'hero-dots');
    dots.setAttribute('aria-hidden', 'true');
    for (var i = 0; i < count; i++) {
      append(dots, 'span', 'hero-dot' + (i === activeIdx ? ' active' : ''));
    }
    return dots;
  }

  function renderResumeHero(slot, display, slideCount, slideIdx, animate) {
    slot.stdHero = null;
    var sig = heroResume.signature + '|' + slideCount + '|' + slideIdx;
    if (slot.signature === sig) return;
    slot.signature = sig;
    var identity = display.identity;
    var ui = slot.resume;
    var hadFocus = slot.contains(document.activeElement);
    var oldKey = hadFocus ? document.activeElement.getAttribute('data-key') : '';
    if (!ui || ui.identity !== identity || ui.slideCount !== slideCount) {
      slot.textContent = '';
      ui = slot.resume = { identity: identity, slideCount: slideCount };
      ui.hero = append(slot, 'section', 'hero');
      var feature = append(ui.hero, 'div', 'feature' + (animate ? ' feature-enter' : ''));
      ui.title = append(feature, 'h1');
      ui.meta = append(feature, 'div', 'metadata');
      ui.meter = append(feature, 'div', 'resume-progress');
      ui.bar = append(append(ui.meter, 'span', 'resume-track'), 'b');
      ui.percent = append(ui.meter, 'span');
      var actions = row(feature, 'actions');
      ui.play = actionPlay(actions, 'feature-main', '', function () { resumeFromHero(identity); }).lastChild;
      button(actions, 'feature-detail', '影片详情', 'pill', function () {
        var current = currentResume(identity);
        if (current) openResumeDetail(current, str(current.episodeKey));
      });
      if (slideCount > 1) {
        button(actions, 'feature-next', '换一部推荐', 'pill', advanceHeroSlide);
      }
      ui.dots = renderHeroDots(feature, slideCount, slideIdx);
      focusIndex = null;
    } else if (ui.dots) {
      Array.prototype.forEach.call(ui.dots.children, function (dot, i) {
        dot.classList.toggle('active', i === slideIdx);
      });
    }
    var artKey = JSON.stringify(display.artwork);
    if (ui.artKey !== artKey) {
      if (ui.art) ui.art.remove();
      ui.art = backdrop(ui.hero, heroResume.record.item, null, animate);
      ui.hero.insertBefore(ui.art, ui.hero.firstChild);
      ui.artKey = artKey;
    }
    text(ui.title, display.title);
    renderMetaPills(ui.meta, [display.next ? '接着看下一集' : '接着看', display.episode]);
    ui.meter.hidden = display.percent === null;
    if (!ui.meter.hidden) {
      ui.bar.style.width = display.percent + '%';
      text(ui.percent, '已看 ' + display.percent + '%');
    }
    text(ui.play, display.next ? '播放下一集' : '继续播放');
    if (hadFocus && !modal && view === tabs.home) {
      moveFocus((oldKey && slot.querySelector('[data-key="' + oldKey + '"]')) || slot.querySelector('[data-key="feature-main"]'));
    }
  }

  function heroArtKey(item, detail) {
    var d = detail || {};
    return [d.backdrop || item.backdrop, d.artworkHero || item.artworkHero,
      item.artworkFallback || d.artworkFallback, d.poster, item.poster].map(str).join('|');
  }

  function renderHome() {
    if (painted !== tabs.home && heroResume.record) {
      heroState.index = 0;
      heroState.preview = null;
    }
    var pane = panes.home;
    var heroSlot = pane.querySelector('.home-hero');
    if (!heroSlot) {
      heroSlot = append(pane, 'div', 'home-hero');
      append(pane, 'div', 'shelves');
    }
    var shelves = pane.querySelector('.shelves');
    var slides = heroSlides();
    var preview = heroState.preview;
    if (preview && !valid(preview)) {
      preview = heroState.preview = null;
    }
    if (!preview && slides.length) {
      if (heroState.index >= slides.length) heroState.index = 0;
      var activeSlide = slides[heroState.index];
      if (activeSlide.kind === 'resume') {
        renderResumeHero(heroSlot, activeSlide.display, slides.length, heroState.index, !!heroSlot.signature);
        renderShelves(shelves);
        syncHeroTimer();
        return;
      }
    }
    heroSlot.resume = null;
    var slideIdx = slides.length ? heroState.index % slides.length : 0;
    var item = preview || (slides[slideIdx] && slides[slideIdx].item) || home.feature;
    var d = item && home.feature && sameWork(item, home.feature) ? home.detail : null;
    var signature = [home.status, home.error, sources.active, sources.status, item && itemKey(item),
      preview ? 'preview' : ('slide:' + slideIdx + '/' + slides.length),
      home.featureStatus, d && d.playLabel, d && d.targetRoute, d && d.targetEpisode].join('|');
    if (heroSlot.signature !== signature) {
      var hadHeroFocus = heroSlot.contains(document.activeElement);
      var oldHeroKey = hadHeroFocus ? document.activeElement.getAttribute('data-key') : '';
      var animate = !!heroSlot.signature && !!item;
      heroSlot.signature = signature;
      if (sources.status !== 'ready' || !sources.active) {
        heroSlot.stdHero = null;
        heroSlot.textContent = '';
        unavailableSource(append(heroSlot, 'div', 'hero-empty'));
        focusIndex = null;
      } else if (item) {
        var route = d ? routeIndex(d) : -1;
        var hasPlay = route >= 0 && sources.enabled.indexOf(sources.active) >= 0;
        var ep = hasPlay ? episodeIndex(d, route) : 0;
        var hasNext = slides.length > 1;
        var std = heroSlot.stdHero;
        var buttonsChanged = false;
        if (!std || !heroSlot.contains(std.hero)) {
          heroSlot.textContent = '';
          std = heroSlot.stdHero = { art: null, artKey: '', hasPlay: null, hasNext: null, dotsCount: 0, current: null };
          std.hero = append(heroSlot, 'section', 'hero');
          std.feature = append(std.hero, 'div', 'feature');
          std.previewTag = append(std.feature, 'span', 'hero-preview-tag', '片单预览');
          std.title = append(std.feature, 'h1', '');
          std.meta = append(std.feature, 'div', 'metadata');
          std.synopsis = append(std.feature, 'p', 'synopsis');
          std.actions = row(std.feature, 'actions');
          std.dots = null;
          buttonsChanged = true;
        }
        std.current = { item: item, d: d, route: route, ep: ep };
        var nextArtKey = heroArtKey(item, d);
        if (std.artKey !== nextArtKey) {
          var nextArt = backdrop(std.hero, item, d, animate);
          std.hero.insertBefore(nextArt, std.art || std.hero.firstChild);
          if (std.art) std.art.remove();
          std.art = nextArt;
          std.artKey = nextArtKey;
        }
        std.previewTag.hidden = !preview;
        text(std.title, nameOf(item));
        renderMetaPills(std.meta, [d && d.meta || item.meta, d && d.remarks || item.remarks]);
        var syn = textValue(d && d.description || item.description);
        text(std.synopsis, syn);
        std.synopsis.hidden = !syn;
        if (std.hasPlay !== hasPlay || std.hasNext !== hasNext) {
          std.actions.textContent = '';
          std.playLabelNode = null;
          if (hasPlay) {
            std.playLabelNode = actionPlay(std.actions, 'feature-main', playTitle(d, route, ep), function () {
              var c = std.current;
              if (c) play(c.item, c.d, c.route, c.ep);
            }).lastChild;
            button(std.actions, 'feature-detail', '影片详情', 'pill', function () {
              if (std.current) openDetail(std.current.item);
            });
          } else {
            button(std.actions, 'feature-main', '影片详情', 'pill primary', function () {
              if (std.current) openDetail(std.current.item);
            });
          }
          if (hasNext) {
            button(std.actions, 'feature-next', '换一部推荐', 'pill', advanceHeroSlide);
          }
          std.hasPlay = hasPlay;
          std.hasNext = hasNext;
          buttonsChanged = true;
        } else if (hasPlay && std.playLabelNode) {
          text(std.playLabelNode, playTitle(d, route, ep));
        }
        var wantDots = !preview && slides.length > 1 ? slides.length : 0;
        if (std.dotsCount !== wantDots) {
          if (std.dots) { std.dots.remove(); std.dots = null; }
          if (wantDots > 1) std.dots = renderHeroDots(std.feature, wantDots, slideIdx);
          std.dotsCount = wantDots;
        } else if (std.dots) {
          Array.prototype.forEach.call(std.dots.children, function (dot, i) {
            dot.classList.toggle('active', i === slideIdx);
          });
        }
        if (buttonsChanged) focusIndex = null;
      } else {
        heroSlot.stdHero = null;
        heroSlot.textContent = '';
        var empty = append(heroSlot, 'div', 'hero-empty');
        if (home.status === 'loading') stateBlock(empty, '正在载入首页', '', true);
        else {
          var box = stateBlock(empty, home.error ? '首页暂时无法加载' : '片单暂无首页推荐', home.error);
          var recovery = row(box, 'actions');
          if (home.error) button(recovery, 'retry-home', '重试', 'pill primary', retryHome);
          button(recovery, 'browse-category', '浏览分类', 'pill', function () { openTab('category'); });
          sourceAction(recovery);
        }
        focusIndex = null;
      }
      if (hadHeroFocus && !modal && view === tabs.home && (!heroSlot.contains(document.activeElement) || !document.activeElement)) {
        moveFocus((oldHeroKey && heroSlot.querySelector('[data-key="' + oldHeroKey + '"]')) || heroSlot.querySelector('[data-key="feature-main"]'));
      }
    }
    renderShelves(shelves);
    syncHeroTimer();
  }

  function renderShelves(lists) {
    var featured = heroResume.record ? heroResume.record.item : null;
    var featuredKey = featured && JSON.stringify([!!heroResume.record, itemKey(featured), str(featured.historyWorkKey || featured.workKey), lastPlaybackKey(featured)]);
    var missingSource = heroResume.record && (sources.status === 'error' || sources.status === 'ready' && !sources.active);
    var catalogError = heroResume.record && (missingSource ? sources.error || '选择片单' : home.error);
    if (lists.homeItems === home.items && lists.shelfSignature === shelf.signature && lists.shelfError === shelf.error &&
      lists.featuredKey === featuredKey && lists.catalogError === catalogError) return;
    lists.homeItems = home.items;
    lists.shelfSignature = shelf.signature;
    lists.shelfError = shelf.error;
    lists.featuredKey = featuredKey;
    lists.catalogError = catalogError;
    var covered = Object.create(null);
    unique(shelf.watch.concat(shelf.following, featured ? [featured] : []), covered);
    var watch = heroResume.record ? shelf.watch.filter(function (item) { return !sameWork(item, featured); }) : shelf.watch;
    var sections = [
      collection(lists, '接着看', watch, 'watch', true, true),
      collection(lists, '我的追剧', shelf.following, 'following', false, !watch.length),
      collection(lists, '推荐', unique(home.items, covered), 'recommend', false, !watch.length && !shelf.following.length)
    ].filter(Boolean);
    sections.forEach(function (section, index) {
      if (lists.children[index] !== section) lists.insertBefore(section, lists.children[index] || null);
    });
    Array.prototype.forEach.call(lists.querySelectorAll('.state'), function (node) { node.remove(); });
    if (shelf.error) {
      var retry = stateBlock(lists, '观看记录暂时无法加载', shelf.error);
      button(row(retry, 'actions'), 'retry-shelf', '重试', 'pill', readShelf);
    }
    if (missingSource) unavailableSource(lists);
    else if (catalogError) {
      var recovery = row(stateBlock(lists, '推荐片单暂时无法加载', catalogError), 'actions');
      button(recovery, 'retry-home', '重试', 'pill', retryHome);
      sourceAction(recovery);
    }
  }

  function retryHome() {
    home.status = 'idle';
    home.error = '';
    show();
  }

  function chooseGroup(v, group, sub) {
    if (group === v.group && sub === v.sub) return;
    v.group = group;
    v.sub = sub;
    ++v.ticket;
    v.items = [];
    v.page = 0;
    v.more = v.unavailable = v.stale = false;
    v.fetchedAt = null;
    v.error = '';
    v.status = 'idle';
    // A different filter starts its result grid at the beginning.
    var panel = panes.category.querySelector('.catalog-results');
    if (panel) panel.scrollTop = 0;
    show();
  }

  function listContent(parent, v) {
    var grid = parent.querySelector('.cards.grid');
    if (!grid) grid = row(parent, 'cards grid');
    var first = v.items.length && itemKey(v.items[0]);
    if (grid.firstKey !== first || grid.children.length > v.items.length) {
      grid.textContent = '';
      grid.firstKey = first;
    }
    if (grid.children.length < v.items.length) {
      var frag = document.createDocumentFragment();
      for (var i = grid.children.length; i < v.items.length; i++) card(frag, v.items[i], v.kind, false, i < (v.kind === 'category' ? 4 : 5));
      grid.appendChild(frag);
    }
    var tail = parent.querySelector('.list-tail');
    if (!tail) tail = append(parent, 'div', 'list-tail');
    ariaBusy(grid, v.status === 'loading');
    if (tail.ticket === v.ticket && tail.state === v.status) return;
    tail.ticket = v.ticket;
    tail.state = v.status;
    tail.textContent = '';
    if (v.error) {
      var box = stateBlock(tail, v.items.length ? '下一页暂时无法加载' : '片单暂时无法加载', v.error);
      button(row(box, 'actions'), 'more', '重试', 'pill primary', function () { listPage(v, v.page > 0); show('more'); });
    } else if (v.status === 'loading') {
      if (v.kind === 'category' && !v.retrying && v.items.length) busy(append(tail, 'p', 'quiet load-row', '正在载入下一页…'), true);
      else if (v.items.length || v.retrying) {
        var pending = button(row(tail, 'load-row'), 'more', v.items.length ? '正在载入下一页…' : '正在重新读取…', 'pill', function () {});
        busy(pending, true).setAttribute('aria-disabled', 'true');
      } else stateBlock(tail, v.kind === 'search' ? '正在搜索' : v.kind === 'folder' ? '正在读取文件夹' : '正在载入片单', '', true);
    } else if (!v.items.length && v.status === 'ready') {
      stateBlock(tail, v.kind === 'search' ? '没有找到「' + v.query + '」' : v.kind === 'folder' ? '此文件夹为空' : '这个分类暂时没有影片',
        v.kind === 'search' ? '可以换个片名，或切换片单再搜。' : '');
    } else if (v.more && v.kind !== 'category') button(row(tail, 'load-row'), 'more', '加载更多', 'pill', function () {
      if (v.status !== 'loading') { listPage(v, true); show('more'); }
    });
  }

  function prefetchCategory(v, panel, cardNode) {
    if (modal || view !== v || !panes.category.contains(panel) || v.status !== 'ready' || !v.more) return;
    var near;
    if (cardNode) {
      near = Array.prototype.indexOf.call(cardNode.parentNode.children, cardNode) >= v.items.length - 8;
    } else {
      var underfilled = (v.items.length < 16 || (panel.clientHeight > 0 && panel.scrollHeight <= panel.clientHeight * 1.35)) && v.page < 5;
      var nearBottom = panel.clientHeight > 0 && panel.scrollTop + panel.clientHeight * 1.8 >= panel.scrollHeight;
      near = underfilled || nearBottom;
    }
    if (near) { listPage(v, true); listContent(panel, v); focusIndex = null; }
  }

  function scheduleCategoryFill(v, panel) {
    if (v.fillFrame) cancelAnimationFrame(v.fillFrame);
    v.fillFrame = requestAnimationFrame(function () {
      v.fillFrame = 0;
      prefetchCategory(v, panel);
    });
  }

  function fetchedLabel(v) {
    return v && v.stale ? '上次片单' : '';
  }

  function renderCategory(v) {
    var pane = panes.category;
    var group = v.group;
    var layout = pane.querySelector('.category-layout');
    if (!layout || layout.groups !== home.groups) {
      var railTop = layout && layout.sidebar ? layout.sidebar.scrollTop : 0;
      pane.textContent = '';
      layout = append(pane, 'div', 'category-layout');
      layout.groups = home.groups;
      var sidebar = layout.sidebar = scrolling(append(layout, 'aside', 'category-rail'), 'groups', 'y');
      append(sidebar, 'p', 'eyebrow', '分类');
      var groups = home.groups.some(function (g) { return g.id === rankGroup.id; }) ? home.groups : home.groups.concat(rankGroup);
      layout.groupButtons = groups.map(function (g) {
        var b = button(sidebar, 'group:' + str(g.id), str(g.name), 'group single-line', function () {
          chooseGroup(v, g, array(g.subs)[0] || null);
        });
        b.groupItem = g;
        return b;
      });
      sidebar.scrollTop = railTop;
      var body = layout.body = append(layout, 'div', 'category-body');
      var head = append(body, 'div', 'section-head');
      layout.heading = append(head, 'h1', 'page-title', group ? str(group.name) : '分类');
      layout.timestamp = append(head, 'span', 'quiet fetched');
      layout.subRail = null;
      layout.subButtons = [];
      var list = layout.list = scrolling(append(body, 'div', 'catalog-results'), 'list', 'y');
      list.addEventListener('scroll', function () { prefetchCategory(v, list); }, { passive: true });
      list.addEventListener('wheel', function (e) { if (e.deltaY > 0) prefetchCategory(v, list); }, { passive: true });
      list.addEventListener('focusin', function (e) {
        var cardNode = e.target.closest('.card');
        if (cardNode) prefetchCategory(v, list, cardNode);
      });
      layout.group = undefined;
      layout.sub = undefined;
    }
    if (layout.group !== group || layout.sub !== v.sub) {
      var groupChanged = layout.group !== group;
      layout.group = group;
      layout.sub = v.sub;
      layout.groupButtons.forEach(function (b) { selectMark(b, b.groupItem === group); });
      text(layout.heading, group ? str(group.name) : '分类');
      if (groupChanged) {
        if (layout.subRail) { layout.subRail.remove(); layout.subRail = null; }
        var subs = array(group && group.subs);
        if (subs.length) {
          var filters = layout.subRail = scrolling(el('div', 'rail sub-rail'), 'subcategories', 'x');
          filters.setAttribute('data-row', '');
          layout.body.insertBefore(filters, layout.list);
          layout.subButtons = subs.map(function (sub) {
            var b = button(filters, 'sub:' + str(sub.id), str(sub.name), 'chip', function () { chooseGroup(v, group, sub); });
            b.subItem = sub;
            return b;
          });
        } else {
          layout.subButtons = [];
        }
      }
      layout.subButtons.forEach(function (b) { selectMark(b, b.subItem === v.sub); });
    }
    var panel = layout.list;
    var isRank = group && group.id === rankGroup.id;
    var unavailable = isRank && (v.unavailable || group.unavailable || group === rankGroup && home.status === 'ready');
    var state = sources.status !== 'ready' || !sources.active ? 'source' :
      unavailable ? 'rank' : !group || group === rankGroup ? 'groups' : 'items';
    text(layout.timestamp, state === 'items' ? fetchedLabel(v) : '');
    if (state !== 'items' || state !== panel.state) panel.textContent = '';
    panel.state = state;
    if (state === 'items') {
      listContent(panel, v);
      if (v.status === 'ready' && v.more && v.items.length < 16) scheduleCategoryFill(v, panel);
      return;
    }
    if (state === 'source') { unavailableSource(panel); return; }
    if (state === 'rank') {
      var box = stateBlock(panel, '当前片单没有提供可用的豆瓣榜单', '');
      var actions = row(box, 'actions');
      if (sources.active !== 'wex' && hasSource('wex')) button(actions, 'rank-wex', '前往王二小片单', 'pill primary', function () {
        chooseSource('select', { id: 'wex' }, false);
      });
      button(actions, 'rank-settings', '片单设置', 'pill', openDrawer);
    } else {
      var missing = stateBlock(panel, home.error ? '分类暂时无法读取' : '正在读取分类', home.error, !home.error);
      if (home.error) {
        var links = row(missing, 'actions');
        button(links, 'retry-home', '重试', 'pill', retryHome);
        sourceAction(links);
      }
    }
  }

  function readSearchHistory() {
    try {
      var parsed = JSON.parse(localStorage.getItem(SEARCH_HISTORY_KEY) || '[]');
      return Array.isArray(parsed) ? parsed.map(str).filter(Boolean).slice(0, 10) : [];
    } catch (e) { return []; }
  }

  function pushSearchHistory(query) {
    var clean = str(query).trim();
    if (!clean) return;
    var list = readSearchHistory().filter(function (item) { return item !== clean; });
    list.unshift(clean);
    if (list.length > 10) list.length = 10;
    try { localStorage.setItem(SEARCH_HISTORY_KEY, JSON.stringify(list)); } catch (e) {}
  }

  function clearSearchHistory() {
    try { localStorage.removeItem(SEARCH_HISTORY_KEY); } catch (e) {}
  }

  function runSearch(v) {
    var query = v.draft.trim();
    if (v.composing || query === v.query && v.status === 'loading') return;
    if (!query) {
      var field = panes.search.querySelector('.field');
      if (field) moveFocus(field);
      return;
    }
    pushSearchHistory(query);
    cancelSuggestions(v);
    v.draft = v.query = query;
    var input = panes.search.querySelector('[data-key="query"]');
    if (input) input.value = query;
    v.status = 'idle';
    show('search-submit');
  }

  function cancelSuggestions(v) {
    if (v.suggestRun) clearTimeout(v.suggestRun.timer);
    v.suggestRun = null;
    v.composing = false;
    if (view === v) drawSuggestions(v, []);
  }

  function drawSuggestions(v, words) {
    var rail = panes.search.querySelector('.suggestions');
    if (!rail || view !== v) return;
    var active = document.activeElement;
    var focused = rail.contains(active) && active.textContent;
    var visible = focusedSlice(words, 8, words.indexOf(focused) >= 0 && focused, Array.prototype.indexOf.call(rail.children, active));
    var existing = new Map();
    Array.prototype.forEach.call(rail.children, function (node) { existing.set(node.textContent, node); });
    var ordered = visible.map(function (word) {
      var node = existing.get(word);
      if (node) existing.delete(word);
      else node = button(rail, 'suggest:' + word, word, 'chip suggestion single-line', function () {
        v.draft = word; runSearch(v);
      });
      return node;
    });
    existing.forEach(function (node) { node.remove(); });
    orderButtons(rail, ordered, active);
    rail.hidden = !visible.length;
    focusIndex = null;
    if (focused && !rail.contains(active)) focusKey('query');
  }

  function suggest(v) {
    var query = v.draft.trim();
    if (v.composing || (v.suggestRun && v.suggestRun.query === query)) return;
    cancelSuggestions(v);
    if (!query) return;
    var run = v.suggestRun = { query: query, seq: ++suggestionSeq, version: revision, local: [], remote: [] };
    function current() {
      return view === v && v.suggestRun === run && v.draft.trim() === query && !v.composing && run.version === revision;
    }
    function read(localOnly) {
      if (!current()) return;
      request('suggest', { query: query, seq: run.seq, localOnly: localOnly }, function (data, error) {
        if (!current() || error || data.seq !== run.seq) return;
        run[localOnly ? 'local' : 'remote'] = array(data.items).filter(function (word) { return typeof word === 'string'; });
        var words = new Set();
        run.remote.concat(run.local).forEach(function (word) { if (word.trim()) words.add(word.trim()); });
        drawSuggestions(v, Array.from(words));
      });
    }
    read(true);
    run.timer = setTimeout(function () { read(false); }, 220);
  }

  function makeSearch(v) {
    var body = append(panes.search, 'div', 'page search-page');
    append(body, 'h1', 'page-title', '搜索');
    var form = row(body, 'search-form', 'form');
    form.onsubmit = function (event) { event.preventDefault(); runSearch(v); };
    var field = append(form, 'input', 'field');
    field.type = 'text';
    field.setAttribute('data-key', 'query');
    field.setAttribute('aria-label', '输入片名');
    field.setAttribute('enterkeyhint', 'search');
    field.autocomplete = 'off';
    field.placeholder = '输入片名';
    field.value = v.draft;
    field.oncompositionstart = function () { cancelSuggestions(v); v.composing = true; };
    function editQuery() {
      v.draft = field.value;
      clear.hidden = !v.draft;
      if (v.query && v.query !== v.draft.trim()) {
        // Retire the submitted query, including any page still in flight.
        v.ticket++;
        v.query = v.error = '';
        v.items = [];
        v.page = 0;
        v.more = false;
        v.status = 'idle';
        renderSearch(v);
      }
      suggest(v);
      focusIndex = null;
    }
    field.oncompositionend = function () { v.composing = false; editQuery(); };
    field.oninput = function (event) {
      if (!event.isComposing && !v.composing) editQuery();
    };
    button(form, 'search-submit', '搜索', 'pill primary', null).type = 'submit';
    var clear = button(form, 'search-clear', '清除', 'pill', function () {
      field.value = '';
      editQuery();
      moveFocus(field);
    });
    var rail = scrolling(row(body, 'suggestions rail'), 'suggestions', 'x');
    rail.setAttribute('aria-label', '搜索联想');
    rail.hidden = true;
    append(body, 'div', 'search-results');
    if (v.draft && v.draft !== v.query) suggest(v);
  }

  function catalogWorks(items) {
    var seen = new Set();
    return items.filter(function (item) {
      var year = textValue(item.meta).match(/(?:19|20)\d{2}/);
      var group = str(item.group);
      var key = str(item.workKey) || (year && ['movie','drama','anime','variety'].indexOf(group) >= 0
        ? JSON.stringify([nameOf(item).trim(), group, year[0], !!item.folder]) : itemKey(item));
      if (seen.has(key)) return false;
      seen.add(key);
      return true;
    });
  }

  function renderSearchDiscovery(results, v) {
    var history = readSearchHistory();
    var hotSeen = Object.create(null);
    var hot = array(home.items).map(nameOf).filter(function (title) {
      var clean = str(title).trim();
      if (!clean || hotSeen[clean]) return false;
      hotSeen[clean] = true;
      return true;
    }).slice(0, 8);
    var sig = JSON.stringify([history, hot]);
    if (results.discoverySig === sig && !results.resultQuery && !results.unavailable) return;
    results.discoverySig = sig;
    results.unavailable = false;
    results.resultQuery = '';
    results.textContent = '';
    if (!history.length && !hot.length) return;
    var wrap = append(results, 'div', 'search-discovery');
    if (history.length) {
      var hSection = append(wrap, 'section', '');
      var hHead = append(hSection, 'div', 'search-block-head');
      append(hHead, 'h2', '', '最近搜索');
      var hChips = row(hSection, 'chip-wrap');
      history.forEach(function (term, i) {
        button(hChips, 'hist:' + i, term, 'chip single-line', function () {
          v.draft = term;
          runSearch(v);
        });
      });
      button(hChips, 'search-clear-history', '清空记录', 'chip', function () {
        clearSearchHistory();
        results.discoverySig = '';
        renderSearch(v);
        focusKey('query');
      });
    }
    if (hot.length) {
      var hotSection = append(wrap, 'section', '');
      var hotHead = append(hotSection, 'div', 'search-block-head');
      append(hotHead, 'h2', '', '热门搜索');
      var hotChips = row(hotSection, 'chip-wrap');
      hot.forEach(function (term, i) {
        button(hotChips, 'hot:' + i, term, 'chip single-line', function () {
          v.draft = term;
          runSearch(v);
        });
      });
    }
    focusIndex = null;
  }

  function renderSearch(v) {
    var pane = panes.search;
    var results = pane.querySelector('.search-results');
    if (!results) { makeSearch(v); results = pane.querySelector('.search-results'); }
    var field = pane.querySelector('[data-key="query"]');
    if (field && document.activeElement !== field && field.value !== v.draft) field.value = v.draft;
    pane.querySelector('[data-key="search-clear"]').hidden = !v.draft;
    if (sources.status !== 'ready' || !sources.active) {
      results.resultQuery = '';
      results.discoverySig = '';
      results.unavailable = true;
      results.textContent = '';
      unavailableSource(results);
    } else if (v.query) {
      results.unavailable = false;
      results.discoverySig = '';
      if (results.resultQuery !== v.query) {
        results.textContent = '';
        append(results, 'h2', 'section-head', '搜索结果');
        results.resultQuery = v.query;
      }
      listContent(results, v);
    } else {
      renderSearchDiscovery(results, v);
    }
  }

  function renderFolder(v) {
    var body = append(panes.stage, 'div', 'page');
    var head = row(body, 'section-head folder-head');
    append(head, 'h1', 'page-title single-line', nameOf(v.item));
    button(head, 'folder-back', '返回', 'pill chip', back);
    if (sources.status !== 'ready' || !sources.active) {
      unavailableSource(body);
    } else if (v.origin !== sources.active) {
      stateBlock(body, '文件夹不在当前片源', '返回后可切回原片源。');
    } else {
      listContent(body, v);
    }
  }

  function setMoreFeedback(v, message) {
    v.feedback = message;
    if (view !== v) return;
    var feedback = panes.more.querySelector('.more-feedback');
    if (feedback) feedback.textContent = message;
  }

  function openFeature(v, feature) {
    if (feature.id === 'history' || feature.id === 'keep') {
      var library = page('library');
      library.section = feature.id;
      push(library);
    } else if (feature.id === 'live-sources') {
      var liveSettings = page('settings');
      liveSettings.section = 'live';
      push(liveSettings);
    } else if (feature.id === 'appearance') {
      var themeSettings = page('settings');
      themeSettings.section = 'appearance';
      push(themeSettings);
    } else if (feature.id === 'updates') {
      openRelease(true);
    } else if (feature.id === 'files' || feature.id === 'cast' || feature.id === 'settings') push(page(feature.id));
    else if (openNative('openFeature', { feature: feature.id }, function (error) {
      setMoreFeedback(v, error ? '无法打开「' + feature.label + '」。' + error : '');
    })) {
      remember(v);
      setMoreFeedback(v, '正在打开' + feature.label + '…');
    }
  }

  function renderMore(v) {
    var pane = panes.more;
    var body = pane.querySelector('.page');
    if (!body) {
      body = append(pane, 'div', 'page');
      append(body, 'h1', 'page-title', '更多');
      featureGroups.forEach(function (group) {
        var section = append(body, 'section', 'more-section');
        append(section, 'h2', '', group.label);
        var cards = row(section, 'feature-grid');
        group.items.forEach(function (feature) {
          var tile = button(cards, 'feature:' + feature.id, '', 'feature-tile', function () { openFeature(v, feature); });
          var icon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
          icon.setAttribute('viewBox', '0 0 24 24');
          icon.setAttribute('aria-hidden', 'true');
          var path = document.createElementNS(icon.namespaceURI, 'path');
          path.setAttribute('d', feature.icon);
          icon.appendChild(path);
          tile.appendChild(icon);
          append(tile, 'span', 'feature-label', feature.label);
          if (feature.id === 'settings') {
            var desc = append(tile, 'span', 'feature-description single-line', '');
            desc.hidden = true;
            body.settingsDesc = desc;
          }
        });
      });
      body.feedback = append(body, 'p', 'notice-inline more-feedback', '');
      body.feedback.setAttribute('role', 'status');
    }
    var sourceDesc = sources.status === 'ready' && sources.active ? '片单 · ' + sourceName(sources.active) : '';
    if (body.settingsDesc) {
      text(body.settingsDesc, sourceDesc);
      body.settingsDesc.hidden = !sourceDesc;
    }
    if (body.feedback) text(body.feedback, v.feedback || '');
  }

  var settingsSections = {
    sources: '片单与播放源',
    live: '直播源管理',
    accounts: '网盘账号',
    appearance: '外观与主题色',
    advanced: '版本与高级设置'
  };

  function readLiveSources(v) {
    var ticket = v.liveTicket = (v.liveTicket || 0) + 1;
    v.liveStatus = 'loading';
    v.liveError = '';
    request('liveSourcesGet', {}, function (data, error) {
      if (ticket !== v.liveTicket) return;
      v.liveStatus = error ? 'error' : 'ready';
      v.liveError = error || '';
      if (!error) {
        v.liveActive = str(data && data.active);
        v.liveList = array(data && data.list);
      }
      if (view === v && v.section === 'live') show();
    });
  }

  function readSettings(v) {
    v.status = 'ready';
    v.section = v.section || 'sources';
    v.colorRole = v.colorRole || 'navigation';
    if (themeSaving) return;
    var ticket = ++v.ticket, write = themeWrite;
    request('themeGet', {}, function (data, error) {
      if (ticket !== v.ticket || write !== themeWrite || themeSaving) return;
      v.themeError = error;
      if (!error) { theme.apply(data); savedTheme = theme.current; syncThemeToggle(); }
      if (view === v && v.section === 'appearance') show();
    });
  }

  function syncRelease(check) {
    clearTimeout(updateTimer);
    var ticket = ++updateRead;
    request(check ? 'updateCheck' : 'updateStatus', check ? { force: false } : {}, function (data, error) {
      if (ticket !== updateRead) {
        if (check) syncRelease(false);
        return;
      }
      if (error) return;
      release = data;
      var wasFocused = document.activeElement === updateBadge;
      visibleWhen(updateBadge, release.available === true);
      var drawerBadge = overlay.querySelector('[data-key="drawer-update"]');
      if (drawerBadge) {
        var drawerFocused = document.activeElement === drawerBadge;
        visibleWhen(drawerBadge, release.available === true);
        if (drawerFocused && drawerBadge.hidden) moveFocus(focusMap().nodes[0]);
      }
      if (!modal && wasFocused && updateBadge.hidden) restoreFocus(view);
      var version = panes.stage.querySelector('.installed-version');
      if (version) text(version, installedLabel());
      if (release.state === 'checking' && !document.hidden) updateTimer = setTimeout(function () { syncRelease(false); }, 800);
    });
  }

  function installedLabel() { return release.installedVersion ? '当前版本 ' + release.installedVersion : '正在读取当前版本…'; }
  function openRelease(force) {
    var origin = { view: view, modal: modal, key: document.activeElement.getAttribute('data-key') };
    if (openNative('openFeature', { feature: 'updates', force: force }, function (error) {
      if (error) { releaseReturn = null; toast(error); }
    })) releaseReturn = origin;
  }
  window.GuanyingReleaseClosed = function () {
    var origin = releaseReturn;
    releaseReturn = null;
    if (origin && origin.view === view && origin.modal === modal) moveFocus(focusKeyNode(origin.key), true);
    syncRelease(false);
  };
  updateBadge.onclick = function () { openRelease(false); };

  function drawerUpdate(head) {
    var node = button(head, 'drawer-update', '有新版本', 'chip drawer-update', updateBadge.onclick);
    node.setAttribute('aria-haspopup', 'dialog');
    node.hidden = release.available !== true;
  }

  function syncThemeToggle() {
    var btn = document.getElementById('nav-theme');
    var label = document.getElementById('nav-theme-label');
    var light = theme.current && theme.current.mode === 'light';
    if (label) label.textContent = light ? '黑夜模式' : '明亮模式';
    if (btn) btn.setAttribute('aria-label', light ? '切换为黑夜模式' : '切换为明亮模式');
  }

  function toggleThemeMode() {
    var nextMode = theme.current && theme.current.mode === 'light' ? 'dark' : 'light';
    var next = Object.assign({}, theme.current, { mode: nextMode });
    themeWrite++;
    theme.apply(next);
    syncThemeToggle();
    toast(nextMode === 'light' ? '已切换至明亮模式' : '已切换至黑夜模式');
    if (view.kind === 'settings' && view.section === 'appearance') show();
    if (!themeSaving) persistTheme();
  }

  function saveTheme(v, changes) {
    var next = Object.assign({}, theme.current, changes);
    if (JSON.stringify(next) === JSON.stringify(theme.current)) return;
    themeWrite++;
    theme.apply(next);
    syncThemeToggle();
    v.themeError = '';
    show();
    if (!themeSaving) persistTheme();
  }

  function persistTheme() {
    var write = themeWrite;
    themeSaving = true;
    request('themeSet', theme.current, function (data, error) {
      themeSaving = false;
      if (!error) savedTheme = data;
      if (write !== themeWrite) { persistTheme(); return; }
      theme.apply(savedTheme);
      syncThemeToggle();
      if (view.kind === 'settings' && view.section === 'appearance') { view.themeError = error; show(); }
      else if (error) toast(error);
    });
  }

  function palette(parent, key, selected, inherit, change) {
    var options = scrolling(row(parent, 'settings-options rail'), key, 'x');
    if (inherit) selectMark(button(options, key + ':auto', '跟随全局', 'chip', function () { change(''); }), !selected);
    Object.keys(theme.colors).forEach(function (id) {
      var color = theme.colors[id];
      var option = button(options, key + ':' + id, '', 'chip swatch-option', function () { change(id); });
      append(option, 'i', 'swatch').style.backgroundColor = color[theme.current.mode === 'light' ? 2 : 1];
      append(option, 'span', '', color[0]);
      selectMark(option, id === selected);
    });
  }

  function appearance(v, parent) {
    var current = theme.current;
    var baseGroup = append(parent, 'section', 'settings-group');
    append(baseGroup, 'h2', 'settings-label', '显示模式');
    var modes = row(baseGroup, 'settings-options');
    [['dark','黑夜模式'],['light','明亮模式']].forEach(function (pair) {
      selectMark(button(modes, 'theme:' + pair[0], pair[1], 'chip', function () { saveTheme(v, { mode: pair[0] }); }), current.mode === pair[0]);
    });
    append(baseGroup, 'h2', 'settings-label', '全局主题色');
    palette(baseGroup, 'accent', current.accent, false, function (id) { saveTheme(v, { accent: id }); });
    var roleGroup = append(parent, 'section', 'settings-group');
    append(roleGroup, 'h2', 'settings-label', '按钮独立配色');
    var roles = scrolling(row(roleGroup, 'settings-options rail'), 'theme-roles', 'x');
    Object.keys(theme.roles).forEach(function (role) {
      selectMark(button(roles, 'role:' + role, theme.roles[role], 'chip', function () {
        v.colorRole = role; show('role:' + role);
      }), v.colorRole === role);
    });
    var role = v.colorRole;
    var selected = current.overrides[role];
    append(roleGroup, 'p', 'quiet settings-note', theme.roles[role] + '按钮 · ' +
      (selected ? theme.colors[selected][0] : '跟随全局（' + theme.colors[current.accent][0] + '）'));
    palette(roleGroup, 'role-color', selected, true, function (id) {
      var overrides = Object.assign({}, current.overrides);
      if (id) overrides[role] = id;
      else delete overrides[role];
      saveTheme(v, { overrides: overrides });
    });
    if (Object.keys(current.overrides).length) button(row(roleGroup, 'actions'), 'reset-roles', '所有按钮跟随全局', 'chip', function () {
      saveTheme(v, { overrides: {} });
    });
    if (v.themeError) append(parent, 'p', 'notice-inline', v.themeError).setAttribute('role', 'alert');
  }

  function renderSettings(v) {
    var root = panes.stage;
    var section = v.section;
    var layout = root.querySelector('.settings-layout');
    if (!layout) {
      layout = append(root, 'div', 'category-layout settings-layout');
      var rail = scrolling(append(layout, 'aside', 'category-rail'), 'settings-rail', 'y');
      append(rail, 'h1', 'settings-title', '设置中心');
      layout.sectionButtons = Object.keys(settingsSections).map(function (key) {
        var b = button(rail, 'settings:' + key, settingsSections[key], 'group', function () {
          if (v.section === key) return;
          v.section = key; layout.pane.scrollTop = 0; show('settings:' + key);
          window.TVProUI.reveal(layout.pane);
        });
        b.sectionKey = key;
        return b;
      });
      layout.pane = scrolling(append(layout, 'section', 'settings-content'), 'settings-content', 'y');
    }
    layout.sectionButtons.forEach(function (b) { selectMark(b, b.sectionKey === section); });
    var pane = layout.pane;
    pane.textContent = '';
    append(pane, 'h2', 'page-title', settingsSections[section]);
    var actions, group;
    if (section === 'sources') {
      group = append(pane, 'section', 'settings-group');
      append(group, 'p', 'quiet settings-note', sources.status === 'ready' ?
        info([sources.active && '当前片单 · ' + sourceName(sources.active), '已启用 ' + sources.enabled.length + ' 个播放源']) :
        sources.error || '正在读取来源…');
      actions = row(group, 'actions');
      button(actions, 'settings-catalog', '选择或添加片单', 'pill primary', openDrawer).setAttribute('aria-haspopup', 'dialog');
      button(actions, 'settings-playback', '管理播放源', 'pill', function () { openDrawer('playback'); }).setAttribute('aria-haspopup', 'dialog');
    } else if (section === 'live') {
      group = append(pane, 'section', 'settings-group');
      append(group, 'h2', 'settings-label', '内置与自定义直播源');
      append(group, 'p', 'quiet settings-note', v.liveStatus === 'ready'
        ? ('当前直播源 · ' + (v.liveActive || '未选择') + '（播放失败时自动切换备用线路与备用源）')
        : (v.liveError || '正在读取直播源列表…'));
      var liveActions = row(group, 'actions');
      button(liveActions, 'settings-open-live', '立即打开直播', 'pill primary', function () {
        openNative('openFeature', { feature: 'live' }, function (error) { if (error) toast(error); });
      });
      var listBox = append(group, 'div', 'live-source-list');
      array(v.liveList).forEach(function (src, idx) {
        var name = str(src.name);
        var active = name === v.liveActive;
        var rowEl = row(listBox, 'settings-inline-row');
        var itemBtn = button(rowEl, 'live-src:' + idx, '', 'source-option', function () {
          request('liveSourceSelect', { name: name }, function (data, error) {
            if (error) { toast(error); return; }
            v.liveActive = str(data && data.active);
            v.liveList = array(data && data.list);
            toast('已切换直播源：' + name);
            if (view === v && v.section === 'live') show('live-src:' + idx);
          });
        });
        append(itemBtn, 'span', 'single-line', name + (src.builtIn ? '（内置精选）' : src.custom ? '（自定义）' : ''));
        append(itemBtn, 'small', '', active ? '当前使用' : '切换');
        selectMark(itemBtn, active);
        if (src.custom) {
          button(rowEl, 'live-del:' + idx, '删除', 'chip', function () {
            request('liveSourceRemove', { name: name }, function (data, error) {
              if (error) { toast(error); return; }
              v.liveActive = str(data && data.active);
              v.liveList = array(data && data.list);
              toast('已删除自定义直播源');
              if (view === v && v.section === 'live') show('settings:live');
            });
          });
        }
      });
      var addGroup = append(pane, 'section', 'settings-group');
      append(addGroup, 'h2', 'settings-label', '添加自定义直播源（M3U / TXT）');
      var liveForm = append(addGroup, 'form', 'settings-form');
      var nameRow = row(liveForm, '');
      var nameInput = append(nameRow, 'input', 'field');
      nameInput.type = 'text';
      nameInput.setAttribute('data-key', 'live-add-name');
      nameInput.placeholder = '源名称（选填，例如：家庭组播）';
      nameInput.value = v.liveAddName || '';
      nameInput.oninput = function () { v.liveAddName = nameInput.value; };
      var urlRow = row(liveForm, '');
      var urlInput = append(urlRow, 'input', 'field');
      urlInput.type = 'url';
      urlInput.setAttribute('data-key', 'live-add-url');
      urlInput.placeholder = 'https://example.com/live.m3u';
      urlInput.value = v.liveAddUrl || '';
      urlInput.oninput = function () { v.liveAddUrl = urlInput.value; };
      var formActions = row(liveForm, 'actions');
      var submitBtn = button(formActions, 'live-add-submit', '添加并启用', 'pill primary', null);
      submitBtn.type = 'submit';
      liveForm.onsubmit = function (event) {
        event.preventDefault();
        var u = str(v.liveAddUrl).trim();
        if (!webUrl(u)) { toast('请输入完整的 HTTP 或 HTTPS 直播源地址'); focusKey('live-add-url'); return; }
        request('liveSourceAdd', { name: str(v.liveAddName).trim(), url: u }, function (data, error) {
          if (error) { toast(error); return; }
          v.liveAddName = '';
          v.liveAddUrl = '';
          v.liveActive = str(data && data.active);
          v.liveList = array(data && data.list);
          toast('已添加并启用自定义直播源');
          if (view === v && v.section === 'live') show('settings-open-live');
        });
      };
    } else if (section === 'accounts') {
      group = append(pane, 'section', 'settings-group');
      append(group, 'p', 'quiet settings-note', '在王二小网盘配置中管理账号和授权。');
      button(row(group, 'actions'), 'settings-wex', '打开网盘账号', 'pill primary', function () { openNative('wexSetup', {}); });
    } else if (section === 'appearance') appearance(v, pane);
    else {
      var versionGroup = append(pane, 'section', 'settings-group');
      append(versionGroup, 'h2', 'settings-label', 'TVPro 版本');
      append(versionGroup, 'p', 'quiet settings-note installed-version', installedLabel());
      button(row(versionGroup, 'actions'), 'check-update', '检查更新', 'pill', function () { openRelease(true); }).setAttribute('aria-haspopup', 'dialog');
      var nativeGroup = append(pane, 'section', 'settings-group');
      append(nativeGroup, 'h2', 'settings-label', '高级设置');
      button(row(nativeGroup, 'actions'), 'settings-native', '打开原生设置', 'pill', function () { openNative('openFeature', { feature: 'settings' }); });
    }
  }

  var libraryTitles = { history: '播放历史', keep: '我的收藏', following: '我的追剧' };

  function readLibrary(v) {
    var section = v.section;
    var ticket = ++v.ticket;
    v.status = 'loading';
    var op = section === 'history' ? 'featureHistory' : section === 'keep' ? 'featureKeep' : 'shelf';
    request(op, {}, function (data, error) {
      if (ticket !== v.ticket || v.section !== section) return;
      v.status = error ? 'error' : 'ready';
      v.error = error;
      if (!error) {
        v.items = section === 'following' ? unique(array(data.watch).concat(array(data.following)).filter(function (item) { return item.followed; })) : array(data.items).filter(valid);
      }
      if (view === v) show();
    });
  }

  function renderLibrary(v) {
    var body = append(panes.stage, 'section', 'page');
    var fromSidebar = v === libraryTabs.keep || v === libraryTabs.history || v === libraryTabs.following;
    var head = row(body, 'section-head');
    append(head, 'h1', 'page-title', libraryTitles[v.section]);
    if (!fromSidebar) button(head, 'library-back', '返回', 'pill', back);
    var libTabs = row(body, 'library-tabs');
    Object.keys(libraryTitles).forEach(function (key) {
      var node = button(libTabs, 'library:' + key, libraryTitles[key], 'chip', function () {
        if (v.section === key) return;
        if (fromSidebar && libraryTabs[key]) {
          remember(v);
          var nextTab = libraryTabs[key];
          if (nextTab.dirty) { nextTab.dirty = false; nextTab.status = 'idle'; }
          view = nextTab;
          screen.scrollTop = 0;
          show('library:' + key);
          return;
        }
        v.section = key; v.status = 'idle'; v.items = []; v.error = '';
        screen.scrollTop = 0;
        show('library:' + key);
      });
      selectMark(node, v.section === key);
    });
    if (v.section !== 'following') {
      button(libTabs, 'library-manage', v.section === 'history' ? '管理历史' : '管理收藏', 'chip', function () {
        if (libraryTabs[v.section]) libraryTabs[v.section].dirty = true;
        openNative('openFeature', { feature: v.section }, function (error) { if (error) toast(error); });
      });
    }
    if (v.items.length) {
      var grid = row(body, 'cards grid');
      var libFrag = document.createDocumentFragment();
      v.items.forEach(function (item, i) { card(libFrag, item, v.section, false, i < 5); });
      grid.appendChild(libFrag);
    }
    if (v.error) {
      var state = stateBlock(body, '暂时无法读取', v.error);
      button(row(state, 'actions'), 'library-retry', '重试', 'pill', function () { v.status = 'idle'; show(); });
    } else if (v.status === 'loading' && !v.items.length) stateBlock(body, '正在读取…', '', true);
    else if (!v.items.length) stateBlock(body, '这里还没有' + libraryTitles[v.section], '');
  }

  function readCast(v) {
    var ticket = ++v.ticket;
    v.status = 'loading';
    request('featureCast', {}, function (data, error) {
      if (ticket !== v.ticket) return;
      v.status = error ? 'error' : 'ready';
      v.error = error;
      v.device = str(data && data.device);
      if (view === v) show();
    });
  }

  function renderTool(v) {
    var cast = v.kind === 'cast';
    var body = append(panes.stage, 'section', 'page tool-page');
    append(body, 'h1', 'page-title', cast ? '接收投屏' : '本地文件');
    var box = stateBlock(body, cast ? v.device || (v.error ? '接收器暂时不可用' : '正在启动接收器…') : '浏览电视上的媒体',
      cast ? v.error || '手机或电脑与电视连接同一局域网，从 DLNA 投屏设备列表选择这台电视。' :
        '可以打开本机或已连接存储设备上的视频。首次访问时，Android 会提示授予文件访问权限。', cast && v.status === 'loading');
    if (cast) box.insertBefore(topbar.querySelector('.brand').cloneNode(true), box.firstChild);
    var actions = row(box, 'actions');
    if (!cast) button(actions, 'open-files', '打开文件浏览器', 'pill primary', function () { openNative('openFeature', { feature: 'files' }); });
    else if (v.error) button(actions, 'retry-cast', '重试接收器', 'pill', function () { v.status = 'idle'; show(); });
    button(actions, 'tool-back', '返回', 'pill', back);
  }

  function stopDiscovery() {
    var run = detailRun;
    if (!run) return;
    detailRun = null;
    clearTimeout(run.timer);
    clearTimeout(run.deferTimer);
    if (run.v.discovery === run) run.v.discovery = null;
    if (run.id) request('detailStop', { searchId: run.id }, function () {});
  }

  function startDiscovery(v) {
    stopDiscovery();
    v.pendingLine = '';
    var run = detailRun = v.discovery = { v: v, id: '', cursor: 0, total: 0, completed: 0, failed: 0,
      deferred: 0, fullScan: false, expanding: false,
      lines: new Map(), done: false, polling: false, error: '' };
    var item = v.item;
    request('detailStart', { origin: v.origin, site: str(item.site), id: str(item.id), title: nameOf(item),
      meta: textValue(item.meta), group: str(item.group), remarks: textValue(item.remarks) }, function (data, error) {
      var id = str(data && data.searchId);
      if (detailRun !== run) {
        if (id) request('detailStop', { searchId: id }, function () {});
        return;
      }
      if (error || !id) {
        run.error = error || '未收到线路查询编号';
        renderDiscovery(v);
        return;
      }
      run.id = id;
      acceptDiscovery(run, data);
      if (view === v && (run.lines.size || run.deferred || run.done)) renderDiscovery(v);
      if (!run.done) pollDiscovery(run);
    });
  }

  function acceptDiscovery(run, data) {
    run.cursor = Math.max(run.cursor, Number(data.cursor) || 0);
    run.total = Number(data.total) || 0;
    run.completed = Number(data.completed) || 0;
    run.failed = Number(data.failed) || 0;
    run.deferred = Number(data.deferred) || 0;
    run.fullScan = !!data.fullScan;
    run.done = !!data.done && !run.expanding;
    array(data.lines).forEach(function (line) {
      if (line && str(line.id)) run.lines.set(str(line.id), line);
    });
  }

  function expandDiscovery(v) {
    if (!v.discovery || !v.discovery.id || !v.discovery.deferred || v.discovery.expanding) return;
    var run = v.discovery;
    run.expanding = true;
    run.done = false;
    updateLineProgress(v);
    request('detailExpand', { searchId: run.id }, function (data, error) {
      if (detailRun !== run) return;
      run.expanding = false;
      if (error) { run.error = error; run.done = true; toast(error); renderDiscovery(v); return; }
      run.deferred = Number(data.deferred) || 0;
      run.total = Number(data.total) || run.total;
      run.completed = Number(data.completed) || run.completed;
      run.done = !!data.done;
      run.fullScan = true;
      renderDiscovery(v);
      if (!run.done) pollDiscovery(run);
    });
  }

  function updateExpandButton(v, count) {
    var btn = v.ui && v.ui.expand;
    if (!btn) return;
    var hasDeferred = !!(v.discovery && v.discovery.deferred > 0);
    // Keep a down-key target even before the first provider responds.
    text(btn, v.expanded ? '收起线路' : !count && !hasDeferred ? '全部线路' :
      hasDeferred ? ('全部线路（已载入 ' + count + ' · 点击加载全部）') : ('全部线路（' + count + '）'));
  }

  function scheduleDiscoveryRender(v, run) {
    if (view !== v || v.discovery !== run) return;
    var elapsed = performance.now() - lastInputAt;
    if (elapsed < 300 && ready(v.line) && v.ui && v.ui.lines.children.length > 0 && !v.expanded && !v.seekLineFocus) {
      updateLineProgress(v);
      updateExpandButton(v, Math.max(run.lines.size, v.localLines.length));
      clearTimeout(run.deferTimer);
      var wait = Math.max(40, Math.ceil(300 - elapsed));
      run.deferTimer = setTimeout(function () {
        run.deferTimer = null;
        if (detailRun !== run || view !== v) return;
        scheduleDiscoveryRender(v, run);
      }, wait);
      return;
    }
    clearTimeout(run.deferTimer);
    run.deferTimer = null;
    renderDiscovery(v);
  }

  function pollDiscovery(run) {
    if (detailRun !== run || !run.id) return;
    clearTimeout(run.timer);
    if (run.polling) { run.again = true; return; }
    run.polling = true;
    run.error = '';
    request('detailPoll', { searchId: run.id, after: run.cursor }, function (data, error) {
      if (detailRun !== run) return;
      run.polling = false;
      var again = run.again;
      run.again = false;
      if (error) run.error = error;
      else {
        acceptDiscovery(run, data);
        again = again || data.moreRows;
        if (again) run.done = false;
      }
      if (view === run.v && view.kind === 'detail' && view.discovery === run) {
        var ui = run.v.ui;
        var incoming = array(data && data.lines);
        var hasVisibleChange = incoming.some(function (line) {
          if (!line) return false;
          var st = str(line.status);
          if (st === 'ready' || st === 'login' || st === 'folder' || st === 'candidate') return true;
          return !!(ui && ui.lines && ui.lines.nodes && ui.lines.nodes.has(str(line.id)));
        });
        if (ui && !hasVisibleChange && !view.expanded && !(data && data.done) && !run.error) {
          updateLineProgress(view);
          updateExpandButton(view, Math.max(run.lines.size, view.localLines.length));
        } else {
          scheduleDiscoveryRender(run.v, run);
        }
      }
      var delay = again ? (data && data.moreRows ? 90 : 140) : 1500;
      if (again || (!error && !run.done)) run.timer = setTimeout(function () { pollDiscovery(run); }, delay);
    });
  }

  window.GuanyingLinesChanged = function (id) {
    if (detailRun && detailRun.id === id && view === detailRun.v) pollDiscovery(detailRun);
  };

  function resumeDiscovery(run) {
    if (detailRun !== run) return;
    run.done = false;
    pollDiscovery(run);
  }

  function prepareLocalLines(v) {
    var d = v.data;
    v.localLines = array(d.routes).map(function (route, r) {
      return { id: 'local:' + r, localIndex: r, source: v.origin, sourceName: d.sourceName,
        site: v.item.site, siteName: d.siteName, vodId: v.item.id, flag: route.flag, name: str(route.name) || str(route.flag),
        claimedResolution: route.claimedResolution, claimedFormat: route.claimedFormat, siteHint: route.siteHint,
        quality: route.quality, verifiedQuality: route.verifiedQuality,
        status: 'ready', episodes: array(route.episodes).map(function (ep, i) {
          return { key: str(ep.key) || 'local:' + i, name: str(ep.name), index: i,
            claimedResolution: ep.claimedResolution, claimedFormat: ep.claimedFormat };
        }) };
    }).filter(function (line) { return line.episodes.length; });
  }

  function ready(line) { return !!line && line.status === 'ready' && array(line.episodes).length > 0; }

  function sameLocalLine(v, local, remote) {
    return !!local && local.localIndex != null && remote.source === v.origin && remote.site === v.item.site &&
      str(remote.vodId) === str(v.item.id) && str(remote.flag) === str(local.flag);
  }

  function findEpisode(line, key, name) {
    if (!ready(line)) return null;
    var eps = line.episodes;
    if (key && (line.localIndex != null || key.indexOf('local:') !== 0)) {
      for (var i = 0; i < eps.length; i++) if (str(eps[i].key) === key) return eps[i];
    }
    if (!name) return null;
    var named = null;
    for (var j = 0; j < eps.length; j++) {
      if (eps[j].name !== name) continue;
      if (named) return null;
      named = eps[j];
    }
    return named;
  }

  function preferredEpisode(v, line) {
    if (v.resumeTarget) return targetEpisode(v, line);
    if (v.data) {
      var index = routeIndex(v.data);
      var local = v.localLines.find(function (l) { return l.localIndex === index; });
      if (local && (line.id === local.id || sameLocalLine(v, local, line))) {
        var ep = local.episodes[episodeIndex(v.data, index)];
        if (ep) return aligned(line, ep.key, ep.name) || line.episodes[0];
      }
    }
    return line.episodes[0];
  }

  function selectEpisode(v, line, ep) {
    v.line = line;
    v.episodeKey = ep ? str(ep.key) : '';
    v.episodeName = ep ? str(ep.name) : '';
    v.range = null;
  }

  function aligned(target, key, name) {
    // Local indices only belong to one published playlist. Resolved lines share native episode keys.
    return findEpisode(target, key.indexOf('local:') !== 0 ? key : '', name);
  }

  function chooseLine(v, line) {
    var ep = v.resumeTarget ? targetEpisode(v, line) :
      v.line ? aligned(line, v.episodeKey, v.episodeName) : preferredEpisode(v, line);
    v.resumingItem = false;
    v.userSelected = true;
    selectEpisode(v, line, ep);
    if (!ep) toast('这条线路未找到对应剧集，请选择要看的那一集');
    else if (v.switchFrom) toast('已选 ' + (line.name || line.siteName) + '，按播放继续本集');
    renderDiscovery(v);
  }

  function qualityMarks(value) {
    var tags = [];
    if (/(?:^|[^a-z0-9])(?:4k|2160p)(?![a-z0-9])/i.test(value)) tags.push('4K');
    if (/原[画畫]/.test(value)) tags.push('原画');
    if (/蓝光|藍光|blu-?ray|(?:^|[^a-z])bd(?:rip|remux)?(?![a-z])/i.test(value)) tags.push('蓝光');
    return tags;
  }

  function targetEpisode(v, line) {
    var target = v.resumeTarget;
    return findEpisode(line, target.key, v.switchFrom && !target.exact ? target.label : '');
  }

  function matchedEpisode(v, line) {
    if (v.resumeTarget) return targetEpisode(v, line);
    var key = v.episodeKey || str((v.data || {}).lastEpisodeKey || v.item.lastEpisodeKey);
    return line === v.line ? findEpisode(line, key, v.episodeName) : aligned(line, key, v.episodeName);
  }

  function lineEvidence(line, ep) {
    var measured = str(line.verifiedQuality);
    var cached = lineQualities.get(line);
    if (cached && cached.episode === ep && cached.measured === measured) return cached;
    var site = str(line.siteName).toLowerCase(), source = str(line.sourceName).toLowerCase();
    var ownName = [line.name, line.flag].map(function (s) { return str(s).toLowerCase(); })
      .filter(function (s) { return s && s !== site && s !== source; });
    var claim = info([line.claimedResolution, line.claimedFormat, line.quality]) ||
      (!line.siteHint ? qualityMarks(ownName.join(' ')).join(' · ') : '');
    var episodeClaim = ep ? info([ep.claimedResolution, ep.claimedFormat]) : '';
    var own = qualityMarks(episodeClaim ? info([ep.claimedResolution || line.claimedResolution, ep.claimedFormat || line.claimedFormat]) : claim);
    var hint = textValue(line.siteHint) || qualityMarks(str(line.siteName)).join(' · ');
    var pixelMatch = measured.match(/(\d{3,5})\s*p\b/i);
    var parsedPixels = pixelMatch ? Number(pixelMatch[1]) : 0;
    var pixels = /4k/i.test(measured) ? Math.max(2160, parsedPixels) : parsedPixels;
    var verified4k = pixels >= 2160;
    var verifiedNon4k = pixels > 0 && pixels < 2160;
    var rankTier = verified4k ? 2 : pixels === 0 ? 1 : 0;
    var evidence = { episode: ep, measured: measured, pixels: pixels,
      verified4k: verified4k, verifiedNon4k: verifiedNon4k, rankTier: rankTier,
      claim: claim, episodeClaim: episodeClaim,
      quality: own.indexOf('4K') >= 0 ? 3 : own.indexOf('原画') >= 0 ? 2 : own.indexOf('蓝光') >= 0 ? 1 : 0, hint: hint };
    lineQualities.set(line, evidence);
    return evidence;
  }

  function linesFor(v) {
    var remote = v.discovery ? Array.from(v.discovery.lines.values()) : [];
    var original = [];
    if (v.origin === sources.active && sources.enabled.indexOf(v.origin) >= 0) {
      v.localLines.forEach(function (local) {
        original.push(remote.find(function (line) { return ready(line) && sameLocalLine(v, local, line); }) || local);
      });
    }
    var all = Array.from(new Set(original.concat(remote)));
    var key = v.resumeTarget ? v.resumeTarget.key : v.episodeKey || str((v.data || {}).lastEpisodeKey || v.item.lastEpisodeKey);
    var name = v.resumeTarget ? '' : v.episodeName;
    return all.map(function (line, index) {
      var ep = matchedEpisode(v, line);
      var evidence = lineEvidence(line, ep);
      var matched = (!key && !name) || !!ep;
      var priority = ready(line) ? (matched ? 0 : 1) : line.status === 'login' || line.status === 'folder' ? 2 : line.action === 'activate' ? 3 : 4;
      return { line: line, priority: priority, evidence: evidence, index: index };
    }).sort(function (a, b) {
      return a.priority - b.priority || b.evidence.rankTier - a.evidence.rankTier ||
        b.evidence.pixels - a.evidence.pixels || b.evidence.quality - a.evidence.quality ||
        Number(!!b.evidence.hint) - Number(!!a.evidence.hint) || a.index - b.index;
    }).map(function (entry) { return entry.line; });
  }

  function reconcileSelection(v, lines) {
    var current = v.line;
    if (v.resumeTarget) {
      var kept = current && lines.find(function (l) { return ready(l) && (l.id === current.id || sameLocalLine(v, current, l)); });
      var matching = kept && (v.userSelected || targetEpisode(v, kept)) ? kept :
        lines.find(function (l) { return targetEpisode(v, l); });
      var offered = matching || kept || lines.find(ready);
      var target = targetEpisode(v, offered);
      if (offered !== current || v.episodeKey !== str(target && target.key)) selectEpisode(v, offered, target);
      return;
    }
    if (v.folderTarget) {
      var file = lines.find(function (l) { return ready(l) && str(l.vodId) === v.folderTarget.id &&
        l.site === v.folderTarget.site && l.source === v.folderTarget.source; });
      if (file) { v.folderTarget = null; v.userSelected = true; selectEpisode(v, file, file.episodes[0]); return; }
    }
    var activeEl = document.activeElement;
    var locked = ready(current) && (v.userSelected || v.interacted ||
      (v.ui && (v.ui.epSection.contains(activeEl) || v.ui.lines.contains(activeEl))));
    if (current) {
      var updated = lines.find(function (l) { return ready(l) && (l.id === current.id || sameLocalLine(v, current, l)); });
      if (updated) {
        if (current !== updated) {
          var ep = current.id === updated.id ? findEpisode(updated, v.episodeKey, v.episodeName) :
            aligned(updated, v.episodeKey, v.episodeName);
          var range = v.range;
          selectEpisode(v, updated, ep);
          v.range = range;
          if (v.lastPlayedLine === current.id && v.playedEpisode) {
            var played = aligned(updated, v.playedEpisode.key, v.playedEpisode.name);
            v.lastPlayedLine = updated.id;
            if (played) v.playedEpisode = { key: str(played.key), name: str(played.name) };
          }
        }
        var refutedAuto = !v.userSelected && lineEvidence(updated, matchedEpisode(v, updated)).verifiedNon4k &&
          !(v.ui && v.ui.epSection.contains(activeEl)) &&
          lines.some(function (l) {
            return ready(l) && !lineEvidence(l, matchedEpisode(v, l)).verifiedNon4k &&
              (!v.episodeKey || !!aligned(l, v.episodeKey, v.episodeName));
          });
        if (locked && !v.resumingItem && !refutedAuto) return;
        if (refutedAuto) locked = false;
      } else v.line = null;
    }
    var first = lines.find(ready);
    var record = v.data && v.data.lastEpisodeKey ? v.data : v.item;
    if (record.lastEpisodeKey && (!v.userSelected || v.resumingItem)) {
      var recent = lines.find(function (l) { return ready(l) && l.source === record.lastSource &&
        l.site === record.lastSite && str(l.vodId) === str(record.lastId) && l.flag === record.lastFlag; });
      var restored = findEpisode(recent, str(record.lastEpisodeKey), '');
      if (restored) {
        if (v.line !== recent || v.episodeKey !== str(restored.key)) selectEpisode(v, recent, restored);
        if (v.resumingItem) {
          v.lastPlayedLine = recent.id;
          v.playedEpisode = { key: str(restored.key), name: str(restored.name) };
          v.resumingItem = false;
        }
        return;
      }
      if (record.state === 'partial' || v.resumingItem) {
        var alternate = lines.find(function (l) { return findEpisode(l, str(record.lastEpisodeKey), ''); });
        var resumed = findEpisode(alternate, str(record.lastEpisodeKey), '');
        if (v.line !== (alternate || first) || v.episodeKey !== str(resumed && resumed.key)) selectEpisode(v, alternate || first, resumed);
        return;
      }
    }
    if (!first || (v.line && locked)) return;
    if (v.data && record.lastEpisodeKey && sources.enabled.indexOf(v.origin) >= 0 && !v.episodeKey) {
      var target = routeIndex(v.data);
      var local = v.localLines.find(function (l) { return l.localIndex === target; });
      if (local) {
        var matchedLocal = lines.find(function (l) { return ready(l) && (l.id === local.id || sameLocalLine(v, local, l)); });
        if (matchedLocal && (!lineEvidence(matchedLocal, matchedEpisode(v, matchedLocal)).verifiedNon4k ||
          lineEvidence(first, matchedEpisode(v, first)).verifiedNon4k)) first = matchedLocal;
      }
    }
    if (v.line !== first) {
      var same = v.episodeKey && aligned(first, v.episodeKey, v.episodeName);
      selectEpisode(v, first, same || preferredEpisode(v, first));
    }
  }

  function playSelection(v, resume) {
    var line = v.line;
    var ep = findEpisode(line, v.episodeKey, v.episodeName);
    if (!ep || openingPlay || nativePending || changingSource) return;
    v.resumeTarget = null;
    v.switchFrom = null;
    v.seekLineFocus = false;
    v.resumingItem = false;
    v.userSelected = true;
    v.lastPlayedLine = line.id;
    v.playedEpisode = { key: str(ep.key), name: str(ep.name) };
    if (line.localIndex != null) {
      play(v.item, v.data, line.localIndex, ep.index);
      return;
    }
    invokeLine(v, line.id, str(ep.key), resume !== false, true);
  }

  function invokeLine(v, lineId, episodeKey, resume, playing) {
    var run = v.discovery;
    if (!run || !run.id || openingPlay || changingSource || nativePending || !playing && v.pendingLine) return;
    var args = { searchId: run.id, lineId: lineId };
    if (episodeKey != null) { args.episodeKey = episodeKey; args.resume = !!resume; }
    if (playing) requestPlay('detailPlay', v.item, args, returned);
    else {
      v.pendingLine = lineId;
      renderDiscovery(v);
      request('detailPlay', args, returned);
    }
    function returned(data, error) {
      if (run !== detailRun) return;
      if (!playing) v.pendingLine = '';
      if (error) {
        if (playing) playedKey = '';
        v.playError = error;
        toast(error);
      } else {
        v.playError = '';
        if (data.refresh) {
          if (playing) playedKey = '';
          if (v.folder) closeDetailFolder(v);
          resumeDiscovery(run);
        }
      }
      renderDiscovery(v);
    }
  }

  function openDetailFolder(v, line) {
    if (modal || !v.discovery || !v.discovery.id) return;
    remember(v);
    var m = modal = { mode: 'folder', v: v, run: v.discovery, line: line, pages: [], returnKey: v.lineReturnKey || 'line:' + str(line.id) };
    v.folder = m;
    overlay.hidden = false;
    overlay.setAttribute('role', 'dialog');
    overlay.setAttribute('aria-modal', 'true');
    overlay.setAttribute('aria-labelledby', 'folder-title');
    surface.setAttribute('aria-hidden', 'true');
    m.panel = scrolling(append(overlay, 'section', 'drawer folder-drawer'), 'detail-folder', 'y');
    enterFolder(m, str(line.folderId), line.name || line.siteName || '网盘目录');
    window.TVProUI.reveal(m.panel, true);
  }

  function enterFolder(m, id, title) {
    var previous = m.pages[m.pages.length - 1];
    if (previous) {
      previous.focus = document.activeElement.getAttribute('data-key');
      previous.scroll = m.panel.scrollTop;
    }
    var page = { id: id, title: title, items: [], seen: new Set(), page: 0, more: false, scroll: 0, focus: '' };
    m.pages.push(page);
    readFolder(m, page);
  }

  function readFolder(m, page) {
    if (page.loading || m.run !== detailRun) return;
    page.loading = true;
    page.error = '';
    page.focus = document.activeElement.getAttribute('data-key');
    page.scroll = page.page ? m.panel.scrollTop : 0;
    drawFolder(m, page);
    var number = page.page + 1;
    request('detailFolder', { searchId: m.run.id, lineId: str(m.line.id), folderId: page.id, page: number }, function (data, error) {
      page.loading = false;
      if (m !== modal || m.run !== detailRun) return;
      page.error = error;
      if (!error) {
        var before = page.items.length;
        array(data.items).forEach(function (item) {
          var key = JSON.stringify([item.id, item.lineId, item.episodeKey]);
          if (page.seen.has(key) || !str(item.id)) return;
          page.seen.add(key); page.items.push(item);
        });
        page.page = number;
        page.more = !!data.more && page.items.length > before;
      }
      if (m.pages[m.pages.length - 1] === page) {
        page.focus = document.activeElement.getAttribute('data-key');
        page.scroll = m.panel.scrollTop;
        drawFolder(m, page);
      }
    });
  }

  function drawFolder(m, page) {
    var panel = m.panel;
    panel.textContent = '';
    var head = row(panel, 'drawer-head');
    append(head, 'h2', 'single-line', page.title).id = 'folder-title';
    drawerUpdate(head);
    button(head, 'folder-up', m.pages.length > 1 ? '上一级' : '返回线路', 'chip', back);
    if (m.pages.length > 1) append(panel, 'p', 'quiet folder-path', m.pages.map(function (p) { return p.title; }).join(' / '));
    page.items.forEach(function (item, i) {
      var node = button(panel, 'file:' + i, '', 'source-option', function () {
        if (openingPlay || nativePending || changingSource) return;
        if (item.folder) enterFolder(m, str(item.folderId || item.id), item.title || item.name || '文件夹');
        else if (str(item.lineId) && item.episodeKey != null) {
          m.v.resumeTarget = null;
          m.v.folderTarget = { id: str(item.id), site: str(item.site || m.line.site), source: str(item.source || m.line.source) };
          invokeLine(m.v, str(item.lineId), str(item.episodeKey), true, true);
        } else toast('该文件尚未返回播放入口');
      });
      append(node, 'span', 'single-line', item.title || item.name || '未命名文件');
      append(node, 'small', '', item.folder ? '文件夹' : '文件');
    });
    if (page.error) {
      append(panel, 'p', 'notice-inline', page.error);
      button(panel, 'folder-more', '重试', 'chip', function () { readFolder(m, page); });
    } else if (!page.items.length && !page.loading) append(panel, 'p', 'quiet', '上游返回了空目录。');
    if (page.loading) busy(append(panel, 'p', 'quiet', page.items.length ? '正在读取下一页…' : '正在读取目录…'), true);
    if (!page.error && (page.more || page.loading && page.page)) button(panel, 'folder-more',
      page.loading ? '正在加载…' : '加载更多', 'chip', function () { readFolder(m, page); }).setAttribute('aria-disabled', String(page.loading));
    panel.scrollTop = page.scroll;
    focusIndex = null;
    moveFocus(focusKeyNode(page.focus) || focusKeyNode('file:0') || focusKeyNode('folder-up'), !!page.focus);
  }

  function closeDetailFolder(v) {
    if (!v.folder || modal !== v.folder) return;
    var key = v.folder.returnKey;
    v.folder = null;
    closeDrawer(key);
  }

  function refreshAfterLogin(v) {
    var login = v.pendingLogin;
    if (view !== v || !login || !login.returned || nativePending || openingPlay) return;
    v.pendingLogin = null;
    if (login.id && v.discovery && v.discovery.id === login.searchId) invokeLine(v, login.id, null, false, false);
    else { startDiscovery(v); renderDiscovery(v); }
  }

  function startLogin(v, line) {
    if (nativePending || openingPlay || changingSource) return;
    v.loginPrompt = null;
    v.pendingLogin = { id: str(line && line.id), searchId: v.discovery && v.discovery.id, returned: false };
    openNative('wexSetup', {}, function (error) {
      if (error) { v.pendingLogin = null; toast(error); }
      else refreshAfterLogin(v);
    });
    renderDiscovery(v);
  }

  var lineStates = { ready: '可播放', candidate: '待核对', login: '需登录', folder: '网盘目录',
    unavailable: '暂不可用', timeout: '请求超时' };

  function lineAction(v, line) {
    if (ready(line)) { chooseLine(v, line); return; }
    if (line.status === 'candidate' && (line.action === 'inspect' || line.action === 'folder')) {
      v.review = line; renderDiscovery(v); focusKey('review-open'); window.TVProUI.reveal(v.ui.reviewBox);
    } else if (line.status === 'login') {
      v.loginPrompt = line;
      renderDiscovery(v);
      focusKey('login-open');
      window.TVProUI.reveal(v.ui.loginBox);
    } else if (line.status === 'folder') {
      openDetailFolder(v, line);
    } else if (line.action === 'activate' || line.action === 'retry') {
      invokeLine(v, str(line.id), null, false, false);
    } else {
      toast(str(line.message) || (line.status === 'candidate' ? '尚未确认这条结果属于当前作品' : '该来源暂未提供可播放的线路'));
    }
  }

  function text(node, value) {
    value = str(value);
    if (node.textContent !== value) node.textContent = value;
  }

  function samePlayerLine(line, old) {
    return (!old.source || line.source === old.source) && line.site === old.site && str(line.vodId) === old.vodId && str(line.flag) === old.flag;
  }

  function selectedAlternate(v, lines) {
    if (v.switchFrom) return lines.find(function (line) { return !samePlayerLine(line, v.switchFrom) && !!matchedEpisode(v, line); });
    if (!v.lastPlayedLine || !v.playedEpisode) return null;
    return lines.find(function (line) {
      return ready(line) && line.id !== v.lastPlayedLine && aligned(line, v.playedEpisode.key, v.playedEpisode.name);
    });
  }

  function lineGrid(v, grid, eligible, limit, prefix) {
    if (!grid.nodes) {
      grid.nodes = new Map();
      grid.addEventListener('focusout', function (event) {
        if (!grid.pinnedOrder || grid.contains(event.relatedTarget)) return;
        setTimeout(function () {
          if (view === v && !modal && !v.review && !v.loginPrompt && !grid.contains(document.activeElement) && panes.stage.contains(grid)) {
            renderLines(v, linesFor(v));
          }
        }, 0);
      });
    }
    var nodes = grid.nodes;
    var focused = document.activeElement;
    if (!grid.contains(focused) && (v.loginPrompt || v.review || v.pendingLogin || v.folder) &&
      str(v.lineReturnKey).indexOf(prefix) === 0) focused = nodes.get(v.lineReturnKey.slice(prefix.length)) || focused;
    var pinned = grid.contains(focused) && eligible.find(function (l) {
      return l.id === focused.line.id || sameLocalLine(v, focused.line, l);
    });
    var index = pinned ? Array.prototype.indexOf.call(grid.children, focused) : -1;
    var visible = focusedSlice(eligible, limit, pinned, index);
    grid.pinnedOrder = !!pinned && eligible[index] !== pinned;
    if (pinned && pinned.id !== focused.line.id) {
      var duplicate = nodes.get(str(pinned.id));
      if (duplicate && duplicate !== focused) duplicate.remove();
      nodes.delete(str(focused.line.id));
      nodes.set(str(pinned.id), focused);
      focused.setAttribute('data-key', prefix + pinned.id);
      focusIndex = null;
    }
    var keep = new Set(visible.map(function (line) { return str(line.id); }));
    nodes.forEach(function (node, id) {
      if (!keep.has(id)) { node.remove(); nodes.delete(id); focusIndex = null; }
    });
    var ordered = visible.map(function (line) {
      var id = str(line.id);
      var node = nodes.get(id);
      if (!node) {
        node = button(grid, prefix + id, '', 'route line-card', function () {
          v.lineReturnKey = node.getAttribute('data-key');
          lineAction(v, node.line);
        });
        node.titleNode = append(node, 'span', 'line-title single-line');
        node.metaNode = append(node, 'span', 'line-meta single-line');
        node.marks = append(node, 'span', 'line-marks');
        nodes.set(id, node);
        focusIndex = null;
      }
      node.line = line;
      node.setAttribute('data-line-state', str(line.status));
      text(node.titleNode, line.name || line.siteName || line.sourceName || '线路');
      var state = line.action === 'activate' ? '切入查询' : lineStates[line.status] || '待核对';
      var episode = matchedEpisode(v, line);
      if (ready(line) && (v.episodeKey || v.resumeTarget) && !episode) state = '需另选集';
      if (line.action === 'retry') state += ' · 重试';
      if (v.pendingLine === id) state = '正在查询';
      text(node.metaNode, info([driveLine(line) ? '网盘' : '', state, line.siteName !== line.name && line.siteName, line.sourceName]));
      var evidence = lineEvidence(line, episode);
      if (node.evidence !== evidence) {
        node.evidence = evidence;
        node.marks.textContent = '';
        if (evidence.measured) append(node.marks, 'small', 'measured', '实测 ' + evidence.measured);
        if (evidence.claim) append(node.marks, 'small', 'claimed', '站标 ' + evidence.claim);
        if (evidence.episodeClaim && evidence.episodeClaim !== evidence.claim) {
          append(node.marks, 'small', 'claimed', '本集站标 ' + evidence.episodeClaim);
        }
        if (evidence.hint) append(node.marks, 'small', 'hint', '站名线索 ' + evidence.hint);
      }
      selectMark(node, !!v.line && v.line.id === id);
      return node;
    });
    orderButtons(grid, ordered, focused);
  }

  function playableNow(v, line) {
    return ready(line) && (!(v.episodeKey || v.resumeTarget) || !!matchedEpisode(v, line));
  }

  function driveLine(line) {
    if (line.status === 'login' || line.status === 'folder') return true;
    return /网盘|雲盤|云盘|夸克|阿里云|百度盘|天翼|迅雷|移动云|移动原画|移动4K|移动高清|115盘|123盘|UC盘|UC原画|UC4K|UC高清|quark|aliyun|alipan|baidupan|pan\.baidu|pan\.uc|pikpak|xunlei/i
      .test([line.flag, line.name, line.siteName, line.site].join(' '));
  }

  function qualityGroup(line, ep) {
    var evidence = lineEvidence(line, ep);
    var resolution = (ep && ep.claimedResolution) || line.claimedResolution || evidence.claim;
    var declared = str(resolution).match(/(\d{3,5})p\b/i);
    var pixels = evidence.pixels || (declared ? Number(declared[1]) : /[48]k/i.test(resolution) ? 2160 : 0);
    if (pixels >= 2160) return 'uhd';
    if (pixels === 1080) return 'fhd';
    if (pixels === 720) return 'hd';
    return pixels || evidence.measured || evidence.claim || evidence.episodeClaim ? 'other' : 'unknown';
  }

  function lineFilterRow(v, parent, field, options) {
    var bar = scrolling(row(parent, 'route-filters'), field, 'x');
    options.forEach(function (option) {
      var btn = button(bar, field + ':' + option[0], option[1], 'chip', function () {
        v[field] = option[0];
        v.visibleLines = 24;
        renderDiscovery(v);
      });
      btn.filter = option[0];
      btn.label = option[1];
    });
    return bar;
  }

  function updateLineFilters(bar, selected, counts) {
    Array.prototype.forEach.call(bar.children, function (btn) {
      selectMark(btn, btn.filter === selected);
      if (counts) text(btn, btn.label + ' ' + (counts[btn.filter] || 0));
    });
  }

  function renderLines(v, all) {
    var ui = v.ui;
    var filters = { all: function () { return true; }, ready: ready,
      login: function (l) { return l.status === 'login' || l.status === 'folder'; },
      pending: function (l) { return l.status === 'candidate'; },
      failed: function (l) { return l.status === 'timeout' || l.status === 'unavailable'; } };
    // Keep failed providers and unverified candidates out of the play shortcuts.
    var recommended = all.filter(function (l) { return playableNow(v, l); });
    var heading = '推荐线路';
    if (!recommended.length && all.length) {
      recommended = all.filter(function (l) {
        return ready(l) || filters.login(l) || l.action === 'activate' || l.action === 'inspect';
      });
      heading = recommended.length ? '待确认线路' : '线路状态';
      if (!recommended.length) recommended = all;
    }
    text(ui.lineTitle, heading);
    lineGrid(v, ui.lines, recommended, 4, 'line:');
    visibleWhen(ui.full, v.expanded);
    updateExpandButton(v, all.length);
    if (!v.expanded) return;
    var kinds = { all: 0 }, qualities = { all: 0 };
    var filtered = all.filter(function (line) {
      if (!filters[v.lineFilter](line)) return false;
      var kind = driveLine(line) ? 'cloud' : 'direct';
      var quality = qualityGroup(line, matchedEpisode(v, line));
      var kindOK = v.lineKind === 'all' || kind === v.lineKind;
      var qualityOK = v.lineQuality === 'all' || quality === v.lineQuality;
      if (qualityOK) { kinds.all++; kinds[kind] = (kinds[kind] || 0) + 1; }
      if (kindOK) { qualities.all++; qualities[quality] = (qualities[quality] || 0) + 1; }
      return kindOK && qualityOK;
    });
    updateLineFilters(ui.filters, v.lineKind, kinds);
    updateLineFilters(ui.qualityFilters, v.lineQuality, qualities);
    updateLineFilters(ui.statusFilters, v.lineFilter);
    lineGrid(v, ui.fullLines, filtered, v.visibleLines, 'all-line:');
    visibleWhen(ui.noLines, !filtered.length);
    visibleWhen(ui.nextLines, filtered.length > v.visibleLines);
  }

  function visibleWhen(node, yes) {
    if (node.hidden === !yes) return;
    node.hidden = !yes;
    focusIndex = null;
  }

  function visualLength(label) {
    var s = str(label).trim();
    var units = 0;
    for (var i = 0; i < s.length; i++) {
      units += s.charCodeAt(i) > 127 ? 1 : 0.56;
    }
    return units;
  }

  function episodeColumns(eps) {
    if (!eps || !eps.length) return 6;
    var lengths = eps.map(function (ep) { return visualLength(ep && ep.name); }).sort(function (a, b) { return a - b; });
    var p80 = lengths[Math.min(lengths.length - 1, Math.floor(lengths.length * 0.8))];
    if (p80 <= 6.2) return 6;
    if (p80 <= 11.5) return 4;
    if (p80 <= 21) return 3;
    return 2;
  }

  function stopEpisodeMarquee(ui) {
    if (!ui) return;
    if (ui.marqueeTimer) { clearTimeout(ui.marqueeTimer); ui.marqueeTimer = 0; }
    if (ui.marqueeNode) {
      ui.marqueeNode.classList.remove('is-marquee');
      ui.marqueeNode.style.removeProperty('--marquee-x');
      ui.marqueeNode.style.removeProperty('--marquee-dur');
      ui.marqueeNode = null;
    }
  }

  function bindEpisodePreview(v, ui) {
    if (ui.epChoicesBound) return;
    ui.epChoicesBound = true;
    ui.epChoices.addEventListener('focusin', function (event) {
      var chip = event.target.closest('.ep-chip');
      if (!chip) return;
      stopEpisodeMarquee(ui);
      var fullLabel = chip.epLabel || chip.textContent;
      if (ui.epPreview) {
        text(ui.epPreview, '当前聚焦 · ' + fullLabel);
        ui.epPreview.hidden = false;
      }
      ui.marqueeTimer = setTimeout(function () {
        if (document.activeElement !== chip) return;
        var viewport = chip.querySelector('.ep-viewport');
        var labelNode = chip.querySelector('.ep-text');
        if (!viewport || !labelNode) return;
        var overflow = labelNode.scrollWidth - viewport.clientWidth;
        if (overflow > 6) {
          var dist = overflow + 18;
          chip.style.setProperty('--marquee-x', '-' + dist + 'px');
          chip.style.setProperty('--marquee-dur', Math.max(3.4, dist / 36).toFixed(2) + 's');
          chip.classList.add('is-marquee');
          ui.marqueeNode = chip;
        }
      }, 350);
    });
    ui.epChoices.addEventListener('focusout', function (event) {
      stopEpisodeMarquee(ui);
      if (event.relatedTarget && ui.epChoices.contains(event.relatedTarget)) return;
      var selected = findEpisode(v.line, v.episodeKey, v.episodeName);
      if (ui.epPreview) {
        text(ui.epPreview, selected ? ('当前已选 · ' + (selected.name || '正片')) : '按方向键查看完整剧集标题');
      }
    });
  }

  var episodePageSize = 40;

  function nextEpisodePage(v, origin, dir) {
    var ui = v.ui, grid = ui.epChoices;
    if (origin.parentNode !== grid) return null;
    var i = Array.prototype.indexOf.call(grid.children, origin);
    var cols = Number(grid.dataset.cols);
    var last = grid.children.length - 1;
    var advance = dir === 'down' && Math.floor(i / cols) === Math.floor(last / cols) ||
      dir === 'right' && i === last;
    var reverse = dir === 'left' && i === 0;
    if (!advance && !reverse) return null;
    var page = ui.pageIndex + (advance ? 1 : -1);
    if (page < 0 || page * episodePageSize >= ui.episodeCount) return null;
    v.range = page;
    renderEpisodes(v);
    var end = grid.children.length - 1;
    return grid.children[reverse ? end : dir === 'right' ? 0 : Math.min(i % cols, Number(grid.dataset.cols) - 1, end)];
  }

  function renderEpisodes(v) {
    var ui = v.ui;
    var line = v.line;
    var eps = ready(line) ? line.episodes : [];
    var selected = findEpisode(line, v.episodeKey, v.episodeName);
    visibleWhen(ui.epSection, eps.length > 1 || (eps.length === 1 && !selected));
    if (ui.epSection.hidden) return;
    bindEpisodePreview(v, ui);
    var size = episodePageSize;
    var pageIndex = Math.min(Math.floor((eps.length - 1) / size),
      v.range == null ? Math.floor(Math.max(0, eps.indexOf(selected)) / size) : v.range);
    text(ui.epTitle, '共 ' + eps.length + ' 项');
    var focusedChip = document.activeElement && ui.epChoices.contains(document.activeElement)
      ? document.activeElement.closest('.ep-chip') : null;
    if (ui.epPreview && !focusedChip) {
      text(ui.epPreview, selected ? ('当前已选 · ' + (selected.name || '正片')) : '按方向键查看完整剧集标题');
      ui.epPreview.hidden = false;
    }
    if (ui.episodeSource !== eps || ui.pageIndex !== pageIndex) {
      var pageEps = eps.slice(pageIndex * size, (pageIndex + 1) * size);
      var cols = episodeColumns(pageEps);
      var sameSlice = ui.pageIndex === pageIndex && ui.epChoices.children.length === pageEps.length &&
        Number(ui.epChoices.dataset.cols) === cols &&
        pageEps.every(function (ep, i) {
          var child = ui.epChoices.children[i];
          var label = ep.name || ('第 ' + (i + 1 + pageIndex * size) + ' 项');
          return child && child.getAttribute('data-key') === 'episode:' + str(ep.key) && child.epLabel === label;
        });
      if (ui.episodeCount !== eps.length) {
        ui.epRanges.textContent = '';
        if (eps.length > size) {
          for (var start = 0; start < eps.length; start += size) {
            (function (n) {
              button(ui.epRanges, 'range:' + n, (n * size + 1) + '–' + Math.min((n + 1) * size, eps.length), 'chip', function () {
                v.range = n;
                renderEpisodes(v);
              });
            })(start / size);
          }
        }
        ui.episodeCount = eps.length;
        focusIndex = null;
      }
      ui.episodeSource = eps;
      ui.pageIndex = pageIndex;
      ui.epChoices.className = 'episode-list ep-cols-' + cols;
      ui.epChoices.dataset.cols = String(cols);
      if (sameSlice) {
        pageEps.forEach(function (ep, i) { ui.epChoices.children[i].ep = ep; });
      } else {
        stopEpisodeMarquee(ui);
        ui.epChoices.textContent = '';
        var epFrag = document.createDocumentFragment();
        pageEps.forEach(function (ep, i) {
          var label = ep.name || ('第 ' + (i + 1 + pageIndex * size) + ' 项');
          var node = button(epFrag, 'episode:' + str(ep.key), '', 'chip ep-chip', function () {
            v.userSelected = true;
            selectEpisode(v, v.line, node.ep);
            playSelection(v, true);
          });
          var vp = append(node, 'span', 'ep-viewport');
          append(vp, 'span', 'ep-text', label);
          node.ep = ep;
          node.epLabel = label;
        });
        ui.epChoices.appendChild(epFrag);
        focusIndex = null;
      }
    }
    Array.prototype.forEach.call(ui.epRanges.children, function (node, i) { selectMark(node, i === pageIndex); });
    visibleWhen(ui.epRanges, eps.length > size);
    Array.prototype.forEach.call(ui.epChoices.children, function (node) {
      selectMark(node, node.ep === selected);
    });
  }

  function updateLineProgress(v, summary) {
    summary = summary || (v.ui && v.ui.lineSummary) || { ready: 0, actionable: false, failed: false };
    var run = v.discovery, count = summary.ready;
    var message;
    if (run && run.error) message = run.error;
    else if (!run || !run.done) message = (count ? '已找到 ' + count + ' 条可播放线路 · ' : '') +
      (run && run.expanding ? '正在加载其余站点…' :
        run && run.total ? '已查 ' + run.completed + '/' + run.total + ' 个站点' : '正在查找播放线路…');
    else if (count && run.deferred > 0) message = '已精选 ' + count + ' 条可播放线路 · 展开「全部线路」可加载其余 ' + run.deferred + ' 个站点';
    else if (count) message = '已找到 ' + count + ' 条可播放线路';
    else if (summary.actionable) message = '选择下方来源继续查看。';
    else if (run.failed || summary.failed) message = '部分来源未响应，可选择对应站点重试。';
    else if (!sources.enabled.length) message = '尚未启用播放来源。';
    else message = '已查询启用的站点，暂未找到匹配本片的线路。';
    if (run && run.failed && count) message += ' · ' + run.failed + ' 个站点查询失败';
    text(v.ui.progress, message);
    busy(v.ui.progress, !run || !run.done && !run.error);
  }

  function renderDiscovery(v) {
    if (view !== v || !v.ui) return;
    var ui = v.ui;
    var run = v.discovery;
    if (run && run.deferTimer) {
      clearTimeout(run.deferTimer);
      run.deferTimer = null;
    }
    if (v.expanded && run && run.deferred > 0 && !run.expanding && !run.error) expandDiscovery(v);
    var oldFocus = document.activeElement;
    var oldKey = oldFocus && oldFocus.getAttribute('data-key');
    var oldEpisode = v.episodeKey, oldName = v.episodeName;
    var all = linesFor(v);
    if (v.switchFrom && v.resumeTarget && !v.resumeTarget.exact) {
      var original = all.find(function (line) { return ready(line) && samePlayerLine(line, v.switchFrom); });
      if (original) {
        // Duplicate episode names receive the native URL fingerprint in their published key.
        var target = v.resumeTarget;
        var originalEpisode = findEpisode(original, target.key + ':' + v.switchFrom.episodeHash, '') || targetEpisode(v, original);
        if (originalEpisode) { target.key = str(originalEpisode.key); target.exact = true; }
      }
    }
    reconcileSelection(v, all);
    if (oldEpisode !== v.episodeKey || oldName !== v.episodeName) {
      all = linesFor(v);
      reconcileSelection(v, all);
    }
    ui.lineSummary = { ready: all.filter(function (l) { return playableNow(v, l); }).length,
      actionable: all.some(function (l) { return ready(l) || l.action === 'inspect' || l.status === 'folder' || l.status === 'login' || l.action === 'activate'; }),
      failed: all.some(function (l) { return l.status === 'timeout' || l.status === 'unavailable'; }) };
    updateLineProgress(v, ui.lineSummary);
    var message = v.playError || (v.resumeTarget && !v.episodeKey ?
      info([v.resumeTarget.label, '尚未匹配续播剧集，请核对后选集']) : '');
    text(ui.playError, message);
    visibleWhen(ui.playError, !!message);
    visibleWhen(ui.sourceSettings, sources.status === 'error' || sources.status === 'ready' &&
      (!sources.active || !sources.enabled.length || !!run && (run.done || run.error) && !all.length));
    var supplement = all.find(function (l) { return ready(l) && l.localIndex == null && (l.description || l.poster); });
    if (supplement && v.supplement !== supplement) {
      v.supplement = supplement;
      updateDetailHead(v);
    }
    renderLines(v, all);
    renderEpisodes(v);
    if (ui.meta) {
      var d = v.data || {}, item = v.item;
      var verified = v.line && v.line.verifiedQuality ? '实测 ' + v.line.verifiedQuality : '';
      renderMetaPills(ui.meta, [d.meta || item.meta, d.remarks || item.remarks, verified]);
    }
    var selected = findEpisode(v.line, v.episodeKey, v.episodeName);
    var label = '查看线路';
    if (selected) {
      label = v.line.episodes.length > 1 && selected.name ? '播放 ' + selected.name : '播放';
      if (v.data && v.line.localIndex === Number(v.data.targetRoute) && selected.index === Number(v.data.targetEpisode) && v.data.playLabel) label = v.data.playLabel;
    } else if (ready(v.line)) label = '选择剧集';
    else if (run && (run.done || run.error) && !all.length) label = '重新查询';
    text(ui.main, label);
    visibleWhen(ui.retry, !!run && (!!run.error || run.done));
    visibleWhen(ui.loginBox, !!v.loginPrompt);
    visibleWhen(ui.reviewBox, !!v.review);
    if (v.review) text(ui.reviewNote, info([v.review.name, v.review.siteName, v.review.note]));
    ui.alternate = selectedAlternate(v, all);
    visibleWhen(ui.altPlay, !!ui.alternate);
    if (!modal && oldKey && (!surface.contains(oldFocus) || oldFocus.closest('[hidden]'))) {
      moveFocus(focusKeyNode(oldKey) || (oldKey.indexOf('all-line:') === 0 && (ui.fullLines.firstChild || ui.filters.firstChild)) ||
        (oldKey.indexOf('line:') === 0 && ui.lines.firstChild) || ui.main);
    }
    if (v.switchFrom) {
      text(ui.switchHint, ui.alternate ? '已保留本集。选择推荐线路后按播放，或选「换线播本集」。' :
        run && (run.done || run.error) ? '暂时没有匹配本集的替代线路，可刷新线路或手动核对剧集。' : '正在查找同集替代线路…');
      visibleWhen(ui.switchHint, true);
      if (!modal && v.seekLineFocus) {
        var alternative = ui.alternate && (ui.lines.nodes.get(str(ui.alternate.id)) || ui.altPlay);
        var destination = alternative || ui.lines.firstChild || (!ui.retry.hidden && ui.retry) || ui.switchHint;
        if (destination !== document.activeElement) moveFocus(destination);
        if (alternative || run && (run.done || run.error)) v.seekLineFocus = false;
      }
    } else visibleWhen(ui.switchHint, false);
    // Async discovery can insert rows above an already focused episode.
    if (!modal && ui.section.contains(document.activeElement) && !ui.intro.contains(document.activeElement) && !ui.scrollFrame) {
      ui.scrollFrame = requestAnimationFrame(function () {
        ui.scrollFrame = 0;
        if (!modal && view === v && ui.section.contains(document.activeElement)) moveFocus(document.activeElement);
      });
    }
  }

  function updateDetailHead(v) {
    if (view !== v || !v.ui) return;
    var ui = v.ui, d = v.data || {}, item = v.item;
    text(ui.title, nameOf(item.title ? item : d));
    var verified = v.line && v.line.verifiedQuality ? '实测 ' + v.line.verifiedQuality : '';
    renderMetaPills(ui.meta, [d.meta || item.meta, d.remarks || item.remarks, verified]);
    text(ui.synopsis, textValue(d.description || item.description || v.supplement && v.supplement.description));
    var imageData = d;
    if (!d.poster && !item.poster && v.supplement && v.supplement.poster) imageData = v.supplement;
    var artKey = [imageData.artworkHero || item.artworkHero, imageData.backdrop || item.backdrop, imageData.artworkFallback || item.artworkFallback, imageData.poster || item.poster].join('|');
    if (ui.artKey !== artKey) {
      if (ui.art) ui.art.remove();
      ui.art = backdrop(ui.intro, item, imageData);
      ui.intro.insertBefore(ui.art, ui.intro.firstChild);
      ui.artKey = artKey;
    }
    visibleWhen(ui.original, v.origin !== sources.active && hasSource(v.origin));
    visibleWhen(ui.keep, !!v.data);
    text(ui.keep, d.kept ? '已收藏' : '收藏');
    selectMark(ui.keep, !!d.kept);
    visibleWhen(ui.follow, !!(d.canFollow || d.followed || item.followed));
    text(ui.follow, d.followed || item.followed ? '已追剧' : '＋ 追剧');
    selectMark(ui.follow, !!(d.followed || item.followed));
    text(ui.metadataError, v.error ? '片单资料暂未读全 · ' + v.error : '');
    visibleWhen(ui.metaRetry, !!v.error);
  }

  function renderDetail(v) {
    var root = panes.stage;
    if (!v.ui || !root.contains(v.ui.section)) {
      var ui = v.ui = {};
      var section = ui.section = append(root, 'article', 'detail');
      ui.intro = append(section, 'div', 'detail-intro');
      var topBar = row(ui.intro, 'detail-top-bar');
      ui.back = button(topBar, 'detail-back', '', 'pill glass-back', back);
      var backIcon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
      backIcon.setAttribute('viewBox', '0 0 24 24');
      backIcon.setAttribute('aria-hidden', 'true');
      var backPath = document.createElementNS(backIcon.namespaceURI, 'path');
      backPath.setAttribute('d', 'M15 18l-6-6 6-6');
      backIcon.appendChild(backPath);
      ui.back.appendChild(backIcon);
      append(ui.back, 'span', '', '返回');
      var head = append(ui.intro, 'div', 'feature');
      ui.title = append(head, 'h1');
      ui.meta = append(head, 'div', 'metadata');
      ui.synopsis = append(head, 'p', 'synopsis');
      var actions = row(head, 'actions detail-actions');
      ui.main = button(actions, 'detail-main', '查看线路', 'pill primary', function () {
        if (findEpisode(v.line, v.episodeKey, v.episodeName)) playSelection(v);
        else if (ready(v.line)) moveFocus(ui.epChoices.firstChild);
        else if (ui.lines.firstChild) moveFocus(ui.lines.firstChild);
        else if (v.discovery && (v.discovery.done || v.discovery.error)) { startDiscovery(v); renderDiscovery(v); }
        else moveFocus(ui.back);
      });
      ui.altPlay = button(actions, 'detail-alternate', '换线播本集', 'pill', function () {
        var line = ui.alternate;
        if (!line) return;
        selectEpisode(v, line, v.switchFrom ? matchedEpisode(v, line) : aligned(line, v.playedEpisode.key, v.playedEpisode.name));
        playSelection(v, true);
      });
      ui.main.setAttribute('data-role', 'playback');
      ui.altPlay.setAttribute('data-role', 'playback');
      ui.keep = button(actions, 'keep', '收藏', 'pill', function () {
        if (!v.data || v.keepPending) return;
        v.keepPending = true;
        request('keep', { origin: v.origin, site: str(v.item.site), id: str(v.item.id), kept: !v.data.kept }, function (data, error) {
          v.keepPending = false;
          if (!error && v.data) { v.data.kept = !!data.kept; libraryTabs.keep.dirty = true; updateDetailHead(v); }
          if (view === v) toast(error || (data.kept ? '已收藏' : '已取消收藏'));
        });
      });
      ui.follow = button(actions, 'follow', '追剧', 'pill follow', function () { setFollow(v, !!(v.item.followed || v.data && v.data.followed)); });
      ui.original = button(actions, 'detail-origin', '切回原片单', 'pill', function () { chooseSource('select', { id: v.origin }, false); });
      ui.metadataError = append(head, 'p', 'quiet');
      var recovery = row(head, 'actions');
      ui.metaRetry = button(recovery, 'meta-retry', '重读片单资料', 'chip', function () { readDetail(v); });
      ui.sourceSettings = sourceAction(recovery);
      var pane = append(section, 'section', 'detail-section');
      var title = append(pane, 'div', 'section-head');
      ui.lineTitle = append(title, 'h2', '', '推荐线路');
      ui.progress = append(title, 'span', 'quiet');
      ui.progress.setAttribute('role', 'status');
      ui.progress.setAttribute('aria-live', 'polite');
      ui.switchHint = append(pane, 'p', 'switch-hint');
      ui.switchHint.setAttribute('data-key', 'switch-hint');
      ui.switchHint.tabIndex = -1;
      ui.switchHint.hidden = true;
      ui.playError = append(pane, 'p', 'notice-inline');
      ui.lines = row(pane, 'line-grid');
      var tools = row(pane, 'actions');
      ui.expand = button(tools, 'detail-expand', '全部线路', 'chip', function () {
        v.expanded = !v.expanded;
        if (v.expanded && v.discovery && v.discovery.deferred > 0) expandDiscovery(v);
        renderDiscovery(v);
        if (v.expanded) {
          moveFocus(ui.filters.firstElementChild);
          screen.scrollTop += ui.full.getBoundingClientRect().top - screen.getBoundingClientRect().top - screen.clientHeight * .12;
          window.TVProUI.reveal(ui.full);
        }
      });
      ui.full = append(pane, 'div', 'all-lines');
      ui.filters = lineFilterRow(v, ui.full, 'lineKind', [['all','全部来源'],['direct','非网盘'],['cloud','网盘']]);
      ui.qualityFilters = lineFilterRow(v, ui.full, 'lineQuality', [
        ['all','全部画质'],['uhd','4K 及以上'],['fhd','1080p'],['hd','720p'],['other','其他'],['unknown','未标注']]);
      ui.statusFilters = lineFilterRow(v, ui.full, 'lineFilter', [
        ['all','全部状态'],['ready','可播放'],['login','目录与授权'],['pending','待检查'],['failed','失败与超时']]);
      ui.fullLines = row(ui.full, 'line-grid');
      ui.noLines = append(ui.full, 'p', 'quiet', '尚无此状态的线路');
      ui.nextLines = button(row(ui.full, 'actions'), 'more-lines', '更多线路', 'chip', function () {
        var firstNew = ui.fullLines.children.length;
        v.visibleLines += 24;
        renderDiscovery(v);
        moveFocus(ui.fullLines.children[firstNew] || ui.fullLines.lastElementChild || ui.filters.firstElementChild);
      });
      ui.retry = button(tools, 'detail-retry', '刷新线路', 'chip', function () {
        if (v.discovery && v.discovery.error && v.discovery.id) resumeDiscovery(v.discovery);
        else startDiscovery(v);
        renderDiscovery(v);
      });
      ui.loginBox = stateBlock(pane, '网盘授权', '打开王二小的网盘配置，完成授权后返回本片刷新线路。');
      var authActions = row(ui.loginBox, 'actions');
      button(authActions, 'login-open', '打开授权', 'pill primary', function () { startLogin(v, v.loginPrompt); });
      button(authActions, 'login-cancel', '取消', 'pill', function () {
        v.loginPrompt = null; renderDiscovery(v); focusKey(v.lineReturnKey || 'detail-main');
      });
      ui.reviewBox = stateBlock(pane, '核对候选作品', '');
      ui.reviewNote = append(ui.reviewBox, 'p');
      var reviewActions = row(ui.reviewBox, 'actions');
      button(reviewActions, 'review-open', '确认是本片，查看线路', 'pill', function () {
        var line = v.review; v.review = null;
        renderDiscovery(v);
        if (!line) return;
        if (line.action === 'folder') openDetailFolder(v, line);
        else invokeLine(v, str(line.id), null, false, false);
      });
      button(reviewActions, 'review-cancel', '返回', 'pill', back);
      ui.epSection = append(section, 'section', 'detail-section episode-section');
      var epHead = append(ui.epSection, 'div', 'section-head');
      append(epHead, 'h2', '', '选集');
      ui.epTitle = append(epHead, 'span', 'quiet');
      ui.epPreview = append(ui.epSection, 'p', 'ep-preview');
      ui.epRanges = scrolling(row(ui.epSection, 'rail sub-rail'), 'episode-ranges', 'x');
      ui.epChoices = row(ui.epSection, 'episode-list');
    }
    updateDetailHead(v);
    renderDiscovery(v);
  }

  function keyed(root) {
    var out = [];
    if (!root || root.hidden || (root.classList && root.classList.contains('pane-inactive'))) return out;
    (function walk(parent) {
      for (var child = parent.firstElementChild; child; child = child.nextElementSibling) {
        if (child.hidden || (child.classList && child.classList.contains('pane-inactive'))) continue;
        if (!child.disabled && child.hasAttribute('data-key')) out.push(child);
        if (child.firstElementChild) walk(child);
      }
    })(root);
    return out;
  }

  function byAttr(nodes, attr, value) {
    if (value == null) return null;
    return nodes.find(function (node) { return node.getAttribute(attr) === value; });
  }

  function surfaceKeyed() {
    var list = [];
    if (!topbar.hidden) list = list.concat(keyed(topbar));
    if (!updateBadge.hidden && !updateBadge.disabled) list.push(updateBadge);
    return list.concat(keyed(paneFor(view)));
  }

  function focusMap() {
    if (focusIndex) return focusIndex;
    var nodes = modal ? keyed(overlay) : surfaceKeyed();
    var map = focusIndex = { nodes: nodes, keys: new Map(), indices: new Map(), cells: new Map(),
      rows: [], groups: [], activeGroup: null, groupIndices: new Map(),
      navs: [], navIndices: new Map(), activeNav: null, updateBadge: null };
    var previous = null, current, columns;
    nodes.forEach(function (node, i) {
      map.keys.set(node.getAttribute('data-key'), node);
      map.indices.set(node, i);
      if (modal) {
        var modalOwner = node.closest('[data-row]') || node;
        if (modalOwner !== previous) {
          columns = Number(modalOwner.dataset && modalOwner.dataset.cols) || Infinity;
          current = null;
          previous = modalOwner;
        }
        if (!current || current.length === columns) { current = []; map.rows.push(current); }
        map.cells.set(node, [map.rows.length - 1, current.length]);
        current.push(node);
        return;
      }
      if (node === updateBadge) {
        map.updateBadge = node;
        return;
      }
      if (topbar.contains(node)) {
        map.navIndices.set(node, map.navs.length);
        map.navs.push(node);
        if (node.getAttribute('aria-current') === 'page') map.activeNav = node;
        return;
      }
      if (node.classList.contains('group')) {
        map.groupIndices.set(node, map.groups.length);
        map.groups.push(node);
        if (node.getAttribute('aria-pressed') === 'true') map.activeGroup = node;
        return;
      }
      var owner = node.closest('[data-row]') || node.parentElement;
      if (owner !== previous) {
        columns = owner.classList.contains('grid') ? (view.kind === 'category' ? 4 : 5) :
          owner.classList.contains('line-grid') || owner.classList.contains('feature-grid') ? 4 :
          owner.classList.contains('episode-list') ? (Number(owner.dataset.cols) || 6) : Infinity;
        current = null;
        previous = owner;
      }
      if (!current || current.length === columns) { current = []; map.rows.push(current); }
      map.cells.set(node, [map.rows.length - 1, current.length]);
      current.push(node);
    });
    return map;
  }

  function focusKeyNode(key) { return key && focusMap().keys.get(key); }
  function focusKey(key) { moveFocus(focusKeyNode(key)); }

  function saveContentFocus(v, node) {
    if (!v || modal || !node || !node.hasAttribute('data-key')) return;
    var activePane = paneFor(v);
    if (!activePane.contains(node) || topbar.contains(node) || node === updateBadge) return;
    var zone = node.getAttribute('data-zone');
    var siblings = zone && node.parentNode ? Array.prototype.indexOf.call(node.parentNode.children, node) : -1;
    v.focus = { key: node.getAttribute('data-key'), item: node.getAttribute('data-item'),
      zone: zone, index: siblings };
  }

  function remember(v) {
    if (painted !== v) return;
    var activePane = paneFor(v);
    saveContentFocus(v, document.activeElement);
    v.scroll.screen = [screen.scrollLeft, screen.scrollTop];
    Array.prototype.forEach.call(activePane.querySelectorAll('[data-scroll]'), function (node) {
      v.scroll[node.getAttribute('data-scroll')] = [node.scrollLeft, node.scrollTop];
    });
  }

  function restoreScroll(v) {
    var remembered = v.scroll;
    var activePane = paneFor(v);
    function restore(node) {
      var pos = remembered[node.getAttribute('data-scroll')] || [0, 0];
      if (node.scrollLeft !== pos[0]) node.scrollLeft = pos[0];
      if (node.scrollTop !== pos[1]) node.scrollTop = pos[1];
    }
    restore(screen);
    if (activePane === panes.stage) {
      Array.prototype.forEach.call(activePane.querySelectorAll('[data-scroll]'), restore);
    }
  }

  function isHomeAnchor(node) {
    return view.kind === 'home' && !!node.closest('.hero, .hero-empty');
  }

  function homeTop() {
    if (screen.scrollTop !== 0) screen.scrollTop = 0;
  }

  function computeScrollPlan(node) {
    var container = node.closest('[data-scroll]') || screen;
    var rect = node.getBoundingClientRect();
    if (!rect.width && !rect.height) return null;
    var axis = container.getAttribute('data-axis');
    var cRect = container.getBoundingClientRect();
    var xTarget = null, dx = 0, yTarget = null, dy = 0;
    if (axis === 'x') {
      var padX = Math.min(20, Math.max(0, (cRect.width - rect.width) / 2));
      if (rect.left < cRect.left + padX) dx = -(cRect.left + padX - rect.left);
      else if (rect.right > cRect.right - padX) dx = rect.right - (cRect.right - padX);
      if (dx) xTarget = container;
      var parentScroll = container.parentElement && container.parentElement.closest('[data-scroll]');
      if (!parentScroll) return xTarget ? { xTarget: xTarget, left: xTarget.scrollLeft + dx } : null;
      container = parentScroll;
      cRect = container.getBoundingClientRect();
    }
    var margin = container === screen && view.kind === 'detail' ? cRect.height * .12 : 20;
    var padY = Math.min(margin, Math.max(0, (cRect.height - rect.height) / 2));
    if (rect.top < cRect.top + padY) dy = -(cRect.top + padY - rect.top);
    else if (rect.bottom > cRect.bottom - padY) dy = rect.bottom - (cRect.bottom - padY);
    if (dy) yTarget = container;
    return (xTarget || yTarget) ? { xTarget: xTarget, left: xTarget && xTarget.scrollLeft + dx,
      yTarget: yTarget, top: yTarget && yTarget.scrollTop + dy } : null;
  }

  function moveFocus(node, restorePosition) {
    if (!node) return;
    var changed = document.activeElement !== node;
    var homeAnchor = isHomeAnchor(node);
    var scrollPlan = (!homeAnchor && !restorePosition && !topbar.contains(node))
      ? computeScrollPlan(node) : null;
    if (changed) {
      try { node.focus({ preventScroll: true }); } catch (e) { node.focus(); }
    }
    if (homeAnchor) {
      if (!changed) homeTop();
    } else if (scrollPlan) {
      if (scrollPlan.xTarget) scrollPlan.xTarget.scrollLeft = scrollPlan.left;
      if (scrollPlan.yTarget) scrollPlan.yTarget.scrollTop = scrollPlan.top;
    }
  }

  function restoreFocus(v, wanted, restorePosition) {
    var nodes = focusMap().nodes;
    var saved = v.focus || {};
    var wantedNode = focusKeyNode(wanted);
    var savedNode = focusKeyNode(saved.key);
    if (savedNode && (topbar.contains(savedNode) || savedNode === updateBadge)) savedNode = null;
    var target = wantedNode || savedNode || byAttr(nodes, 'data-item', saved.item);
    if (!target && saved.zone) {
      var same = nodes.filter(function (n) { return n.getAttribute('data-zone') === saved.zone; });
      target = same[Math.min(Math.max(0, saved.index), same.length - 1)];
    }
    if (!target) {
      var defaults = {
        home: ['feature-main', 'retry-home', 'choose-source', 'nav-home'],
        detail: ['detail-main', 'choose-source', 'detail-back'],
        search: ['query', 'nav-search'],
        more: ['feature:files', 'nav-more'],
        settings: ['settings:' + (v.section || 'sources'), 'nav-more'],
        library: ['library:' + v.section, 'library-back'],
        cast: ['tool-back'], files: ['open-files', 'tool-back'],
        folder: ['folder-back', 'choose-source', 'nav-search'],
        category: [v.group ? 'group:' + str(v.group.id) : '', home.groups[0] ? 'group:' + str(home.groups[0].id) : '', 'retry-home', 'choose-source', 'nav-category']
      };
      var keys = defaults[v.kind];
      for (var i = 0; !target && i < keys.length; i++) target = byAttr(nodes, 'data-key', keys[i]);
    }
    var finalTarget = target || nodes[0];
    topbarFallbackView = !wantedNode && !!finalTarget && topbar.contains(finalTarget) &&
      (v.kind === 'home' || v.kind === 'category') ? v : null;
    moveFocus(finalTarget, !!restorePosition && !!savedNode && finalTarget === savedNode);
  }

  function show(preferred) {
    var v = view;
    var same = painted === v && v.version === revision;
    if (same) remember(v);
    prepare(v);
    demand(v);
    var oldFocus = document.activeElement;
    var activePane = paneFor(v);
    var stable = same && ['detail', 'settings'].indexOf(v.kind) >= 0;
    Object.keys(panes).forEach(function (name) {
      var p = panes[name];
      var isActive = p === activePane;
      if (name === 'stage') {
        p.hidden = !isActive;
      } else {
        p.hidden = false;
        p.classList.toggle('pane-inactive', !isActive);
        if (isActive) p.removeAttribute('aria-hidden');
        else p.setAttribute('aria-hidden', 'true');
      }
    });
    if (activePane === panes.stage) {
      if (!stable) panes.stage.textContent = '';
    } else if (panes.stage.firstChild) {
      panes.stage.textContent = '';
    }
    topbar.hidden = v.kind === 'detail';
    document.body.className = v.kind;
    var tab = v.kind === 'folder' ? 'search' :
      v.kind === 'library' && (v.section === 'keep' || v.section === 'history') ? v.section :
      ['library','files','cast','settings'].indexOf(v.kind) >= 0 ? 'more' : v.kind;
    Array.prototype.forEach.call(topbar.querySelectorAll('.nav'), function (b) {
      if (b.getAttribute('data-key') === 'nav-' + tab) b.setAttribute('aria-current', 'page');
      else b.removeAttribute('aria-current');
    });
    if (v.kind === 'home') renderHome();
    else if (v.kind === 'category') renderCategory(v);
    else if (v.kind === 'search') renderSearch(v);
    else if (v.kind === 'more') renderMore(v);
    else if (v.kind === 'settings') renderSettings(v);
    else if (v.kind === 'folder') renderFolder(v);
    else if (v.kind === 'library') renderLibrary(v);
    else if (v.kind === 'files' || v.kind === 'cast') renderTool(v);
    else renderDetail(v);
    painted = v;
    focusIndex = null;
    if (activePane === panes.stage ? !stable : !same) restoreScroll(v);
    var recoverFallback = !modal && topbarFallbackView === v && topbar.contains(oldFocus) &&
      ((v.kind === 'home' && keyed(activePane).length > 0) ||
       (v.kind === 'category' && ((v.group && !!focusKeyNode('group:' + str(v.group.id))) ||
         !!focusKeyNode('retry-home') || !!focusKeyNode('retry-sources') || !!focusKeyNode('choose-source'))));
    if (!modal && (preferred || !same || recoverFallback || !surface.contains(oldFocus) || oldFocus.closest('[hidden], .pane-inactive'))) {
      restoreFocus(v, preferred, !preferred && !recoverFallback);
    }
    if (!same && !topLevelTabs[v.kind]) window.TVProUI.reveal(screen);
    if (!autoChecked && (heroResume.record || home.status === 'ready' || home.status === 'error' ||
      sources.status === 'error' || sources.status === 'ready' && (!sources.active || v.kind !== 'home'))) {
      autoChecked = true;
      setTimeout(function () { syncRelease(true); }, 0);
    }
  }

  function push(v) {
    sidebarReturn = null;
    cancelPresentation();
    remember(view);
    if (view.kind === 'search') cancelSuggestions(view);
    stack.push(view);
    view = v;
    show();
  }

  function openTab(kind, preferred) {
    sidebarReturn = null;
    if (view === tabs[kind]) {
      if (kind === 'home') { homeTop(); focusKey('feature-main'); }
      return;
    }
    cancelPresentation();
    stopDiscovery();
    remember(view);
    if (view.kind === 'search') cancelSuggestions(view);
    stack = kind === 'home' ? [] : [tabs.home];
    view = tabs[kind];
    if (kind === 'home') { heroState.index = 0; heroState.preview = null; view.focus = null; view.scroll.screen = [0, 0]; }
    else clearHeroTimer();
    show(preferred || (kind === 'home' ? 'feature-main' : ''));
    if (kind === 'home') homeTop();
  }

  function openSidebarNav(id) {
    if (id === 'theme') { toggleThemeMode(); return; }
    sidebarReturn = null;
    if (id === 'sources') { openDrawer(); return; }
    if (id === 'live') {
      openNative('openFeature', { feature: 'live' }, function (error) { if (error) toast(error); });
      return;
    }
    if (id === 'keep' || id === 'history') {
      var target = libraryTabs[id];
      if (view.kind === 'library' && view.section === id) {
        screen.scrollTop = 0;
        restoreFocus(view);
        return;
      }
      cancelPresentation();
      stopDiscovery();
      remember(view);
      if (view.kind === 'search') cancelSuggestions(view);
      stack = [tabs.home];
      if (target.section !== id) {
        target.section = id;
        target.status = 'idle';
        target.items = [];
        target.error = '';
        target.focus = null;
        target.scroll = Object.create(null);
      } else if (target.dirty) {
        target.dirty = false;
        target.status = 'idle';
      }
      view = target;
      show();
      return;
    }
    openTab(id);
  }

  function openDetail(item, resumeTarget) {
    if (item.folder === true) {
      var folder = page('folder', item);
      folder.origin = str(item.source) || sources.active;
      push(folder);
      return;
    }
    var next = page('detail', item);
    next.origin = str(item.source) || sources.active;
    prepare(next);
    next.resumeTarget = resumeTarget || null;
    if (home.detail && home.feature && itemKey(home.feature) === itemKey(item) && next.origin === sources.active) {
      next.data = home.detail;
      next.status = 'ready';
      prepareLocalLines(next);
    }
    push(next);
  }

  function openNative(op, args, done) {
    if (changingSource || nativePending || openingPlay) return false;
    var pending = nativePending = { view: view, key: document.activeElement.getAttribute('data-key') };
    pending.id = request(op, args, function (_, error) {
      if (nativePending !== pending) return;
      nativePending = null;
      if (done) done(error);
      else if (error) toast(error);
    });
    return true;
  }

  function cancelPresentation() {
    finishOpening(true);
    if (!nativePending) return;
    window.TV.cancelPresentation(nativePending.id);
    releaseReturn = null;
    var owner = nativePending.view;
    nativePending = null;
    if (owner.kind === 'more') setMoreFeedback(owner, '');
    owner.pendingLogin = null;
  }

  function openDrawer(mode) {
    if (modal) return;
    var triggerKey = surface.contains(document.activeElement) ? document.activeElement.getAttribute('data-key') : '';
    remember(view);
    modal = { mode: mode === 'playback' ? 'playback' : 'list', name: '', url: '', error: '', returnKey: triggerKey || (view.focus && view.focus.key) };
    overlay.hidden = false;
    overlay.setAttribute('role', 'dialog');
    overlay.setAttribute('aria-modal', 'true');
    overlay.setAttribute('aria-labelledby', 'drawer-title');
    drawDrawer(sources.active ? (modal.mode === 'playback' ? 'enable:' : 'src:') + sources.active : 'add-source');
    surface.setAttribute('aria-hidden', 'true');
    if (sources.status === 'error') { readSources(); drawDrawer(); }
  }

  function closeDrawer(preferred) {
    if (!modal) return;
    cancelPresentation();
    if (typeof preferred !== 'string') preferred = modal.returnKey;
    if (modal.mode === 'folder') {
      preferred = modal.returnKey;
      modal.v.folder = null;
    }
    modal = null;
    focusIndex = null;
    overlay.hidden = true;
    overlay.textContent = '';
    surface.removeAttribute('aria-hidden');
    restoreFocus(view, typeof preferred === 'string' ? preferred : '');
  }

  function addForm(m, drawer) {
    var form = append(drawer, 'form', '');
    var nameLabel = append(form, 'label', '', '片源名称');
    var name = append(nameLabel, 'input', 'field');
    name.setAttribute('data-key', 'source-title');
    name.type = 'text';
    name.autocomplete = 'off';
    name.placeholder = '例如：家庭片库';
    name.value = m.name;
    name.oninput = function () { m.name = name.value; };
    var urlLabel = append(form, 'label', '', '配置地址');
    var url = append(urlLabel, 'input', 'field');
    url.setAttribute('data-key', 'source-url');
    url.type = 'url';
    url.autocomplete = 'off';
    url.placeholder = 'https://';
    url.value = m.url;
    url.oninput = function () { m.url = url.value; };
    function submit() {
      if (changingSource) return;
      var key = !m.name.trim() ? 'source-title' : !webUrl(m.url) ? 'source-url' : '';
      if (key) {
        m.error = key === 'source-title' ? '请输入片源名称' : '请输入完整的 HTTP 或 HTTPS 配置地址';
        drawDrawer(key);
        return;
      }
      chooseSource('add', { name: m.name.trim(), url: m.url.trim() }, true);
    }
    form.onsubmit = function (event) { event.preventDefault(); submit(); };
    button(form, 'source-submit', changingSource ? '正在添加…' : '添加片源', 'pill primary', null).type = 'submit';
  }

  function togglePlayback(id, m) {
    if (savingPlayback || changingSource) return;
    var enabled = sources.enabled.slice();
    var index = enabled.indexOf(id);
    if (index >= 0) enabled.splice(index, 1);
    else enabled.push(id);
    savingPlayback = true;
    request('playbackSources', { enabled: enabled }, function (data, error) {
      savingPlayback = false;
      if (error) m.error = error;
      else { applySources(data); m.error = ''; show(); }
      if (modal === m) drawDrawer('enable:' + id);
      else if (error) toast(error);
    });
  }

  function drawDrawer(preferred) {
    var m = modal;
    if (!m || m.mode === 'folder') return;
    var active = document.activeElement.getAttribute('data-key');
    var old = overlay.querySelector('.drawer');
    var oldScroll = old && old.mode === m.mode ? old.scrollTop : 0;
    overlay.textContent = '';
    var panel = scrolling(append(overlay, 'section', 'drawer'), 'drawer', 'y');
    panel.mode = m.mode;
    var head = row(panel, 'drawer-head');
    append(head, 'h2', '', m.mode === 'add' ? '添加片源' : '片单与播放源').id = 'drawer-title';
    drawerUpdate(head);
    var close = button(head, 'drawer-close', '×', 'icon', closeDrawer);
    close.setAttribute('aria-label', '关闭来源设置');
    if (m.mode === 'add') addForm(m, panel);
    else {
      var choices = row(panel, 'library-tabs');
      [['list','片单来源'],['playback','播放来源']].forEach(function (entry) {
        var node = button(choices, 'mode:' + entry[0], entry[1], 'chip', function () {
          m.mode = entry[0]; m.error = ''; drawDrawer('mode:' + entry[0]);
        });
        selectMark(node, m.mode === entry[0]);
      });
      var playback = m.mode === 'playback';
      append(panel, 'p', 'quiet drawer-info', playback ? '详情会从已启用的来源查找播放线路，可多选。' : '首页、分类和搜索使用这套片单。');
      if (sources.status === 'loading') busy(append(panel, 'p', 'quiet', '正在读取来源…'), true);
      if (sources.status === 'error') {
        append(panel, 'p', 'quiet', sources.error);
        button(panel, 'retry-src', '重试', 'pill', function () { readSources(); drawDrawer(); });
      }
      if (sources.status === 'ready' && !sources.list.length) append(panel, 'p', 'quiet', '尚未添加来源。');
      sources.list.forEach(function (src) {
        var id = str(src.id);
        var selected = playback ? sources.enabled.indexOf(id) >= 0 : id === sources.active;
        var node = button(panel, (playback ? 'enable:' : 'src:') + id, '', 'source-option', function () {
          if (playback) togglePlayback(id, m);
          else if (id === sources.active) closeDrawer();
          else chooseSource('select', { id: id }, true);
        });
        append(node, 'span', 'single-line', src.name || id);
        append(node, 'small', '', playback ? (selected ? '已启用' : '未启用') : (selected ? '当前片单' : ''));
        selectMark(node, selected);
      });
      var actions = row(panel, 'actions');
      button(actions, 'add-source', '＋ 添加片源', 'pill', function () {
        if (changingSource || nativePending || savingPlayback) return;
        m.mode = 'add'; m.error = ''; drawDrawer('source-title');
      });
      if (changingSource) busy(append(panel, 'p', 'quiet notice-inline', '正在切换片单…'), true);
    }
    if (m.error) append(panel, 'p', 'notice-inline', m.error).setAttribute('role', 'alert');
    panel.scrollTop = oldScroll;
    focusIndex = null;
    moveFocus(focusKeyNode(preferred) || focusKeyNode(active) || focusKeyNode(m.mode === 'add' ? 'source-title' : 'src:' + sources.active) || focusMap().nodes[0]);
    if (!old || old.mode !== m.mode) window.TVProUI.reveal(panel, true);
  }

  function back() {
    cancelPresentation();
    if (modal) {
      if (modal.mode === 'folder') {
        if (modal.pages.length > 1) {
          modal.pages.pop(); drawFolder(modal, modal.pages[modal.pages.length - 1]);
        } else closeDetailFolder(modal.v);
      } else if (modal.mode === 'add' && !changingSource) {
        modal.mode = 'list';
        modal.error = '';
        drawDrawer('add-source');
      } else {
        closeDrawer();
      }
      return true;
    }
    if (view.kind === 'detail' && (view.loginPrompt || view.review)) {
      view.loginPrompt = null; view.review = null;
      renderDiscovery(view);
      focusKey(view.lineReturnKey || 'detail-main');
      return true;
    }
    if (!stack.length) return false;
    sidebarReturn = null;
    if (view.kind === 'detail') stopDiscovery();
    remember(view);
    if (view.kind === 'search') cancelSuggestions(view);
    view = stack.pop();
    show();
    return true;
  }
  window.GuanyingBack = back;

  window.GuanyingExternalSearch = function (query) {
    query = str(query).trim();
    if (!query) return;
    var search = tabs.search;
    cancelSuggestions(search);
    search.draft = search.query = query;
    search.status = 'idle';
    var field = panes.search.querySelector('.field');
    if (field) field.value = query;
    if (modal) closeDrawer();
    if (view !== search) {
      openTab('search');
    } else {
      show('search-submit');
    }
  };

  window.GuanyingNativeSourceChanged = function () {
    sourceRefreshPending = true;
    readSources();
  };

  window.GuanyingPlayerReturned = function (change) {
    finishOpening(false);
    libraryTabs.history.dirty = true;
    if (!change || !valid(change.item)) return;
    var target = { key: str(change.episodeKey), label: str(change.episodeName), exact: change.exactEpisode === true };
    if (modal) closeDrawer();
    if (view.kind !== 'detail' || itemKey(view.item) !== itemKey(change.item)) openDetail(change.item, target);
    var v = view;
    v.resumeTarget = target;
    v.switchFrom = change;
    v.returnSeek = { key: target.key, positionMs: Number(change.positionMs) };
    v.seekLineFocus = true;
    v.playError = '';
    v.userSelected = v.resumingItem = false;
    renderDiscovery(v);
  };

  window.GuanyingResume = function (activityResumed) {
    if (activityResumed) { window.TVProUI.motionSetting(); syncRelease(false); readHero(); }
    if (sources.status !== 'ready') return;
    var v = view;
    if (activityResumed) {
      if (v.kind === 'detail' && v.pendingLogin) {
        v.pendingLogin.returned = true;
        refreshAfterLogin(v);
      } else if (playedKey) {
        returningFromPlayer = true;
        libraryTabs.history.dirty = true;
        if (v.kind === 'detail' && playedKey === itemKey(v.item)) {
          v.resumingItem = false;
          if (v.discovery && v.discovery.id) pollDiscovery(v.discovery);
          renderDiscovery(v);
        }
      }
      if (v.kind === 'library') { readLibrary(v); }
      if (!modal && !surface.contains(document.activeElement)) restoreFocus(v);
    }
    scheduleShelf();
  };

  function nextFocus(origin, dir) {
    var map = focusMap();
    if (modal) {
      var mCell = map.cells.get(origin);
      if (!mCell) return map.nodes[0] || null;
      if (dir === 'left') return mCell[1] > 0 ? map.rows[mCell[0]][mCell[1] - 1] : null;
      if (dir === 'right') return mCell[1] + 1 < map.rows[mCell[0]].length ? map.rows[mCell[0]][mCell[1] + 1] : null;
      if (dir === 'up') {
        if (mCell[0] <= 0) return null;
        var mPrev = map.rows[mCell[0] - 1];
        return mPrev[Math.min(mCell[1], mPrev.length - 1)];
      }
      var mNext = map.rows[mCell[0] + 1];
      return mNext ? mNext[Math.min(mCell[1], mNext.length - 1)] : null;
    }
    var activeNav = map.activeNav || map.navs[0] || null;
    var activeGroup = map.activeGroup || map.groups[0] || null;
    if (origin === map.updateBadge) {
      if (dir === 'down') return (map.rows[0] && map.rows[0][0]) || activeGroup || activeNav;
      if (dir === 'left') {
        var topRow = map.rows[0];
        return (topRow && topRow[topRow.length - 1]) || activeGroup || activeNav;
      }
      return null;
    }
    var navIdx = map.navIndices.get(origin);
    if (navIdx != null) {
      if (dir === 'up') return map.navs[navIdx - 1] || null;
      if (dir === 'down') return map.navs[navIdx + 1] || null;
      if (dir === 'right') {
        if (sidebarReturn && sidebarReturn.view === view && surface.contains(sidebarReturn.node) &&
          !topbar.contains(sidebarReturn.node) && !sidebarReturn.node.disabled && !sidebarReturn.node.closest('[hidden]')) {
          var ret = sidebarReturn.node;
          sidebarReturn = null;
          return ret;
        }
        sidebarReturn = null;
        return activeGroup || (map.rows[0] && map.rows[0][0]) || map.updateBadge || null;
      }
      return null;
    }
    var group = map.groupIndices.get(origin);
    if (view.kind === 'search' && dir === 'up' && origin.classList.contains('suggestion')) return map.keys.get('query');
    if (group != null) {
      if (dir === 'up') return map.groups[group - 1] || map.updateBadge || null;
      if (dir === 'down') return map.groups[group + 1] || null;
      if (dir === 'left') {
        if (activeNav) sidebarReturn = { view: view, node: origin };
        return activeNav;
      }
      if (dir === 'right' && map.rows[0]) return byAttr(map.rows[0], 'aria-pressed', 'true') || map.rows[0][0];
      return null;
    }
    if (view.kind === 'detail' && view.ui) {
      var pageTarget = nextEpisodePage(view, origin, dir);
      if (pageTarget) return pageTarget;
    }
    var cell = map.cells.get(origin);
    if (!cell) return (map.rows[0] && map.rows[0][0]) || activeGroup || map.nodes[0];
    if (dir === 'left') {
      if (cell[1] > 0) return map.rows[cell[0]][cell[1] - 1];
      if (activeGroup) return activeGroup;
      if (activeNav) sidebarReturn = { view: view, node: origin };
      return activeNav;
    }
    if (dir === 'right') {
      if (cell[1] + 1 < map.rows[cell[0]].length) return map.rows[cell[0]][cell[1] + 1];
      if (cell[0] === 0 && map.updateBadge) return map.updateBadge;
      return null;
    }
    if (dir === 'up') {
      if (cell[0] > 0) {
        var prev = map.rows[cell[0] - 1];
        return prev[Math.min(cell[1], prev.length - 1)];
      }
      return map.updateBadge || null;
    }
    var next = map.rows[cell[0] + 1];
    return next ? next[Math.min(cell[1], next.length - 1)] : null;
  }

  function keyName(event) {
    var keys = { ArrowLeft: 'left', Left: 'left', ArrowRight: 'right', Right: 'right',
      ArrowUp: 'up', Up: 'up', ArrowDown: 'down', Down: 'down', Enter: 'enter',
      Escape: 'back', Esc: 'back', BrowserBack: 'back', GoBack: 'back', Tab: 'tab' };
    return keys[event.key] || ({ 37: 'left', 38: 'up', 39: 'right', 40: 'down',
      13: 'enter', 23: 'enter', 27: 'back', 461: 'back', 9: 'tab' })[event.keyCode];
  }

  document.addEventListener('keydown', function (event) {
    var dir = keyName(event);
    if (!dir || event.isComposing || event.keyCode === 229 || view.composing) return;
    if (dir === 'up' || dir === 'down' || dir === 'left' || dir === 'right' || dir === 'enter' || dir === 'tab') {
      lastInputAt = performance.now();
    }
    initialFocus = false;
    view.interacted = true;
    topbarFallbackView = null;
    if ((dir === 'up' || dir === 'down' || dir === 'left' || dir === 'right' || dir === 'tab') && !modal) view.seekLineFocus = false;
    var origin = document.activeElement;
    if (dir === 'back') {
      event.preventDefault();
      if (!back() && !event.repeat) request('background', {}, function () {});
      return;
    }
    if (dir === 'tab') {
      var nodes = focusMap().nodes;
      if (nodes.length) {
        event.preventDefault();
        var index = nodes.indexOf(origin) + (event.shiftKey ? -1 : 1);
        moveFocus(nodes[(index + nodes.length) % nodes.length]);
      }
      return;
    }
    if (dir === 'enter') {
      if (event.repeat) { event.preventDefault(); return; }
      if (origin && origin.tagName === 'INPUT' && !origin.editing) {
        event.preventDefault();
        origin.editing = true;
        request('keyboard', {}, function (data, error) {
          if (error) { origin.editing = false; toast(error); }
        });
      } else if (origin && origin.tagName === 'BUTTON') {
        event.preventDefault();
        origin.click();
      }
      return;
    }
    if (origin && origin.tagName === 'INPUT' && (dir === 'left' || dir === 'right')) {
      var cursor = origin.selectionStart;
      if (cursor != null && (origin.selectionEnd !== cursor || (dir === 'left' && cursor > 0) ||
        (dir === 'right' && cursor < origin.value.length))) return;
    }
    event.preventDefault();
    if (!modal && dir === 'down' && view.kind === 'category' && origin.getAttribute('data-zone') === 'category') {
      prefetchCategory(view, origin.closest('.catalog-results'), origin);
    }
    var next = nextFocus(origin, dir);
    if (next) moveFocus(next);
  });

  document.addEventListener('focusin', function (event) {
    if (!modal) {
      saveContentFocus(view, event.target);
      if (isHomeAnchor(event.target)) homeTop();
      if (view === tabs.home) {
        var shelfCard = event.target.closest && event.target.closest('.shelves .card');
        if (shelfCard && shelfCard.itemData && !heroResume.record) {
          clearHeroTimer();
          if (heroState.previewTimer) clearTimeout(heroState.previewTimer);
          var targetItem = shelfCard.itemData;
          heroState.previewTimer = setTimeout(function () {
            if (view !== tabs.home || heroResume.record || modal || screen.scrollTop > 220) return;
            if (heroState.preview && itemKey(heroState.preview) === itemKey(targetItem)) return;
            heroState.preview = targetItem;
            renderHome();
          }, 260);
        } else if (event.target.closest && event.target.closest('.home-hero')) {
          if (heroState.previewTimer) { clearTimeout(heroState.previewTimer); heroState.previewTimer = 0; }
          syncHeroTimer();
        }
      }
    }
  });
  document.addEventListener('visibilitychange', function () {
    syncHeroTimer();
  });
  document.addEventListener('click', function (event) {
    var button = event.target.closest('button');
    var key = button && button.getAttribute('data-key');
    if (button && (openingPlay && openingPlay.key !== key || nativePending && nativePending.key !== key)) cancelPresentation();
    if (!modal) view.seekLineFocus = false;
    initialFocus = false;
    view.interacted = true;
    topbarFallbackView = null;
    if (event.target.tagName === 'INPUT') event.target.editing = true;
  }, true);
  document.addEventListener('input', function (event) { if (event.target.tagName === 'INPUT') event.target.editing = true; });
  document.addEventListener('focusout', function (event) { if (event.target.tagName === 'INPUT') event.target.editing = false; });
  var previousHeight = window.innerHeight;
  window.addEventListener('resize', function () {
    if (window.innerHeight > previousHeight * 1.12 && document.activeElement.tagName === 'INPUT') document.activeElement.editing = false;
    previousHeight = window.innerHeight;
    focusIndex = null;
  });
  overlay.addEventListener('click', function (e) { if (e.target === overlay) closeDrawer(); });
  Array.prototype.forEach.call(topbar.querySelectorAll('.nav'), function (b) {
    b.onclick = function () { openSidebarNav(b.getAttribute('data-key').slice(4)); };
  });
  syncThemeToggle();
  resetResources();
  syncRelease(false);
  readHero();
  readSources();
  show();
})();
