(function () {
  'use strict';

  var roles = [], permissions = [], categories = [];
  var cur = null;
  var canWrite = false;

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  function toast(msg) {
    var t = document.getElementById('toast');
    t.textContent = msg;
    t.classList.add('show');
    clearTimeout(t.__timer);
    t.__timer = setTimeout(function () { t.classList.remove('show'); }, 2600);
  }

  function api(url, opt) {
    return fetch(url, opt || {}).then(function (r) {
      return r.text().then(function (text) {
        var body = {};
        try { body = text ? JSON.parse(text) : {}; } catch (e) { body = {}; }
        if (!r.ok) throw new Error(body.message || ('请求失败 ' + r.status));
        return body;
      });
    });
  }

  /* 分组顺序就是页面上的顺序：先把"能看见哪些页签"放最上面，
     因为这是最常改的一项，也是这次权限收敛的主角 */
  var GROUP_ORDER = ['menu', 'chat', 'kb', 'eval', 'cs', 'admin'];
  var GROUP_LABEL = {
    menu: '页面与菜单（决定左侧导航可见哪些页签）',
    chat: '问答与缓存',
    kb: '知识库',
    eval: '评测',
    cs: '客服',
    admin: '系统管理'
  };

  // 菜单权限点 → 页面，用来在右侧显示"这个角色登录后能进哪几页"
  var MENU_PAGE = {
    'menu:console': '工作台',
    'menu:chat': '问答工作台',
    'menu:cs': '智能客服',
    'menu:kb': '知识管理',
    'menu:eval': '运营与评测'
  };

  function groupOf(code) {
    return groupOfKey(code.split(':')[0]);
  }

  function groupOfKey(k) {
    return GROUP_LABEL[k] || '其他';
  }

  function groupKeyOf(code) {
    var k = code.split(':')[0];
    return GROUP_ORDER.indexOf(k) >= 0 ? k : 'other';
  }

  function renderRoleList() {
    var box = document.getElementById('roleList');
    if (!roles.length) { box.innerHTML = '<div class="empty">暂无角色</div>'; return; }
    box.innerHTML = roles.map(function (r) {
      var active = cur && cur.id === r.id ? ' active' : '';
      // 接口只给 permIds，菜单名在这里用 permissions 表反查，避免多一个后端字段
      var codes = (r.permIds || []).map(function (id) {
        var p = permissions.filter(function (x) { return x.id === id; })[0];
        return p ? p.code : '';
      }).filter(Boolean);
      var menus = codes.filter(function (c) { return c.indexOf('menu:') === 0; })
        .map(function (c) { return MENU_PAGE[c]; }).filter(Boolean);
      var menuLine = r.code === 'admin'
        ? '全部页面'
        : (menus.length ? menus.join(' / ') : '无页面权限');
      return '<div class="role-item' + active + '" data-id="' + r.id + '">'
        + '<div class="rn">' + esc(r.name) + (r.builtin ? ' <span class="tag gray">内置</span>' : '') + '</div>'
        + '<div class="rc">' + esc(r.code) + ' · ' + (r.permIds || []).length + ' 个权限点 · ' + r.userCount + ' 人</div>'
        + '<div class="rc">可见：' + esc(menuLine) + '</div>'
        + '</div>';
    }).join('');
  }

  function renderDetail() {
    var detail = document.getElementById('detail');
    if (!cur) return;
    document.getElementById('curName').textContent = cur.name + '（' + cur.code + '）';
    document.getElementById('curDesc').textContent = cur.description || '';
    document.getElementById('btnSave').disabled = !canWrite || (cur.builtin && cur.code === 'admin');
    document.getElementById('btnDelRole').style.display = (canWrite && !cur.builtin) ? '' : 'none';

    var groups = {};
    permissions.forEach(function (p) {
      var k = groupKeyOf(p.code);
      (groups[k] = groups[k] || []).push(p);
    });

    var html = '';
    GROUP_ORDER.concat(['other']).forEach(function (k) {
      if (!groups[k]) return;
      html += '<div class="perm-group-title">' + esc(groupOfKey(k)) + '</div>';
      html += '<div class="perm-tools">'
        + '<button type="button" class="link-btn" data-check="all" data-group="' + k + '">全选</button>'
        + '<button type="button" class="link-btn" data-check="none" data-group="' + k + '">清空</button>'
        + '</div>';
      html += '<div class="checks exclusive" data-group="' + k + '">';
      groups[k].forEach(function (p) {
        var on = (cur.permIds || []).indexOf(p.id) >= 0 ? ' checked' : '';
        html += '<label><input type="checkbox" class="perm-cb" data-code="' + esc(p.code) + '" value="' + p.id + '"' + on + ' />'
          + esc(p.name) + ' <span class="mono">' + esc(p.code) + '</span></label>';
      });
      html += '</div>';
    });

    html += '<div class="perm-group-title">数据范围（可检索的知识分类）</div>';
    var hasAll = (cur.scopes || []).indexOf('ALL') >= 0;
    html += '<div class="checks" style="margin-bottom:10px">'
      + '<label style="width:auto"><input type="checkbox" id="scopeAll"' + (hasAll ? ' checked' : '') + ' /> 全部分类</label>'
      + '</div>';
    html += '<div class="checks" id="scopeBox"' + (hasAll ? ' style="display:none"' : '') + '>';
    categories.forEach(function (c) {
      var on = (cur.scopes || []).indexOf(c.id) >= 0 ? ' checked' : '';
      html += '<label style="width:auto"><input type="checkbox" class="scope-cb" value="' + esc(c.id) + '"' + on + ' />'
        + esc(c.name) + '</label>';
    });
    if (!categories.length) html += '<span class="desc">没有读到分类（知识服务未启动时会这样）</span>';
    html += '</div>';
    html += '<div class="hint" style="margin-left:0">数据范围决定这个角色在问答里能检索到哪些分类的文档；越权在 SQL 层过滤，不是前端隐藏。</div>';

    html += '<div class="perm-group-title">登录后能进哪几页</div>'
      + '<div class="nav-preview" id="navPreview"></div>';

    detail.innerHTML = html;

    var all = document.getElementById('scopeAll');
    if (all) {
      all.onchange = function () {
        document.getElementById('scopeBox').style.display = all.checked ? 'none' : 'flex';
      };
    }

    detail.querySelectorAll('[data-check]').forEach(function (btn) {
      btn.onclick = function () {
        var g = btn.getAttribute('data-group');
        var on = btn.getAttribute('data-check') === 'all';
        detail.querySelectorAll('.checks[data-group="' + g + '"] .perm-cb').forEach(function (cb) {
          cb.checked = on;
        });
        paintPreview();
      };
    });
    detail.addEventListener('change', function (e) {
      if (e.target && e.target.classList.contains('perm-cb')) paintPreview();
    });

    paintPreview();
  }

  // 勾了哪些 menu:* → 预览"登录后左侧导航长什么样"
  function paintPreview() {
    var box = document.getElementById('navPreview');
    if (!box) return;
    var on = Array.prototype.slice.call(document.querySelectorAll('#detail .perm-cb:checked'))
      .map(function (el) { return el.getAttribute('data-code'); });
    var isAdmin = cur && cur.code === 'admin';
    var names = Object.keys(MENU_PAGE).filter(function (code) {
      return isAdmin || on.indexOf(code) >= 0;
    }).map(function (c) { return MENU_PAGE[c]; });

    if (!names.length) {
      box.innerHTML = '<span class="desc">一个页面都没有——这个角色登录后会直接看到"无权访问"。</span>';
    } else {
      box.innerHTML = names.map(function (n) {
        return '<span class="nav-chip">' + esc(n) + '</span>';
      }).join('');
    }
  }

  function loadRoles() {
    return api('/api/auth/admin/roles').then(function (rs) {
      roles = rs || [];
      if (!cur && roles.length) cur = roles[0];
      else if (cur) cur = roles.filter(function (r) { return r.id === cur.id; })[0] || roles[0];
      renderRoleList();
      renderDetail();
    });
  }

  function loadCategories() {
    return api('/api/kb/categories').then(function (res) {
      categories = (res.items || res || []).map(function (c) {
        return { id: c.id, name: c.name };
      });
    }).catch(function () { categories = []; });
  }

  function save() {
    if (!cur) return;
    // 只取权限点复选框。数据范围的复选框 class 是 scope-cb，混进来会得到 NaN
    var permIds = Array.prototype.slice.call(document.querySelectorAll('#detail .perm-cb'))
      .filter(function (el) { return el.checked; })
      .map(function (el) { return Number(el.value); })
      .filter(function (n) { return !isNaN(n); });

    var all = document.getElementById('scopeAll');
    var scopes;
    if (all && all.checked) {
      scopes = ['ALL'];
    } else {
      scopes = Array.prototype.slice.call(document.querySelectorAll('#scopeBox .scope-cb:checked'))
        .map(function (el) { return el.value; });
      if (!scopes.length) scopes = ['ALL'];
    }

    document.getElementById('btnSave').disabled = true;
    api('/api/auth/admin/roles/' + cur.id, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ permIds: permIds, scopes: scopes })
    }).then(function () {
      toast('已保存，相关用户权限在 60 秒内生效');
      return loadRoles();
    }).catch(function (e) { toast(e.message); })
      .finally(function () { document.getElementById('btnSave').disabled = !canWrite; });
  }

  function createRole() {
    var code = document.getElementById('nCode').value.trim();
    var name = document.getElementById('nName').value.trim();
    var desc = document.getElementById('nDesc').value.trim();
    if (!/^[a-z][a-z0-9_]{1,30}$/.test(code)) { toast('编码需为小写字母开头，2-31 位'); return; }
    api('/api/auth/admin/roles', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code: code, name: name || code, description: desc, permIds: [], scopes: ['ALL'] })
    }).then(function (res) {
      document.getElementById('mask').classList.remove('show');
      document.getElementById('nCode').value = '';
      document.getElementById('nName').value = '';
      document.getElementById('nDesc').value = '';
      cur = { id: res.id };
      return loadRoles();
    }).catch(function (e) { toast(e.message); });
  }

  document.addEventListener('DOMContentLoaded', function () {
    if (window.Auth) {
      window.Auth.ready().then(function (me) {
        document.getElementById('who').textContent = me.displayName + ' · ' + (me.roles || []).join(',');
        canWrite = window.Auth.can('admin:role:write');
        document.getElementById('btnNewRole').style.display = canWrite ? '' : 'none';
        return api('/api/auth/admin/roles/permissions');
      }).then(function (ps) {
        permissions = ps || [];
        return loadCategories();
      }).then(loadRoles);
    }

    document.getElementById('roleList').addEventListener('click', function (e) {
      var item = e.target.closest('.role-item');
      if (!item) return;
      var id = Number(item.getAttribute('data-id'));
      cur = roles.filter(function (r) { return r.id === id; })[0];
      renderRoleList();
      renderDetail();
    });

    document.getElementById('btnSave').onclick = save;

    document.getElementById('btnDelRole').onclick = function () {
      if (!cur || !confirm('确认删除角色「' + cur.name + '」？')) return;
      api('/api/auth/admin/roles/' + cur.id, { method: 'DELETE' })
        .then(function () { cur = null; toast('已删除'); return loadRoles(); })
        .catch(function (e) { toast(e.message); });
    };

    document.getElementById('btnNewRole').onclick = function () {
      document.getElementById('mask').classList.add('show');
    };
    document.getElementById('dlgCancel').onclick = function () {
      document.getElementById('mask').classList.remove('show');
    };
    document.getElementById('dlgSave').onclick = createRole;
  });
})();