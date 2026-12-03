(function () {
  'use strict';

  var colors = {
    'warm-ivory': ['暖象牙', '#F5F6FA', '#161B26'],
    'cyan-tech': ['科技青', '#38BDF8', '#0369A1'],
    'amber-cinema': ['影院琥珀', '#E8A849', '#914D06'],
    'emerald-signal': ['翡翠绿', '#34D399', '#047857'],
    'cobalt-pulse': ['钴蓝', '#60A5FA', '#1D4ED8'],
    'crimson-stage': ['舞台绯红', '#F87171', '#B91C1C']
  };
  var roles = { navigation: '导航', playback: '播放', detail: '详情操作', episodes: '选集',
    category: '分类', search: '搜索', settings: '设置' };
  var theme = window.TVProTheme = { colors: colors, roles: roles, apply: apply };

  function known(id) { return Object.prototype.hasOwnProperty.call(colors, id); }

  function apply(value) {
    value = value || {};
    var light = value.mode === 'light';
    var accent = known(value.accent) ? value.accent : 'warm-ivory';
    var root = document.documentElement;
    var overrides = {};
    root.setAttribute('data-theme', light ? 'light' : 'dark');
    root.setAttribute('data-accent', accent);
    root.style.setProperty('--accent', colors[accent][light ? 2 : 1]);
    Object.keys(roles).forEach(function (role) {
      var id = value.overrides && value.overrides[role];
      if (known(id)) overrides[role] = id;
      root.style.setProperty('--' + role, colors[overrides[role] || accent][light ? 2 : 1]);
    });
    theme.current = { mode: light ? 'light' : 'dark', accent: accent, overrides: overrides };
  }

  var initial;
  try { initial = JSON.parse(window.TV.themeSync()); } catch (e) { /* Older hosts use the default theme. */ }
  apply(initial);
})();
