/* 知识管理页脚本
   - 上传/轮询/删除：由 upload.js 负责（两个页面共用同一套逻辑）
   - 这里补四件事：指标卡、知识库分类（增删改 + 筛选 + 改归属）、文档表（带分类列）、审计流水
   接口：GET/POST /api/kb/categories、PATCH/DELETE /api/kb/categories/{id}、
        POST /api/kb/categories/assign、GET /api/kb/stats、GET /api/trace/recent */

document.addEventListener('DOMContentLoaded', function () {
    var App = window.App;

    /* ---------- 页内锚点 ---------- */

    var subnav = document.getElementById('subnav');
    var links = Array.prototype.slice.call(subnav.querySelectorAll('a'));

    function setActive(id) {
        links.forEach(function (a) {
            a.classList.toggle('active', a.getAttribute('href') === '#' + id);
        });
    }

    links.forEach(function (a) {
        a.addEventListener('click', function () { setActive(a.getAttribute('href').slice(1)); });
    });

    var sectionIds = ['kbCat', 'kb', 'audit'];
    var ticking = false;

    // 用「最后一个越过视口上沿的区块」判断高亮，比 IntersectionObserver 稳
    function syncActive() {
        var line = window.scrollY + 160;
        var current = sectionIds[0];
        sectionIds.forEach(function (id) {
            var el = document.getElementById(id);
            if (el && el.getBoundingClientRect().top + window.scrollY <= line) current = id;
        });
        // 触底时强制高亮最后一块，否则短页面滚到底也可能一直是第一项
        var doc = document.documentElement;
        if (window.scrollY + window.innerHeight >= doc.scrollHeight - 40) {
            current = sectionIds[sectionIds.length - 1];
        }
        setActive(current);
        ticking = false;
    }

    window.addEventListener('scroll', function () {
        if (!ticking) {
            ticking = true;
            requestAnimationFrame(syncActive);
        }
    }, { passive: true });
    syncActive();
    setTimeout(syncActive, 300);

    /* ---------- 指标卡 ---------- */

    function num(n) {
        return typeof n === 'number' ? n : 0;
    }

    async function loadKpis() {
        var s = await App.fetchStats();
        var state = document.getElementById('kbState');

        if (!s) {
            document.getElementById('kbChunks').textContent = '--';
            document.getElementById('kbDocs').textContent = '--';
            document.getElementById('kbAvg').textContent = '--';
            if (state) { state.className = 'tag tag-red'; state.textContent = '服务不可用'; }
            return;
        }

        var docNames = Object.keys(s.documents || {});
        var chunks = num(s.totalChunks);
        document.getElementById('kbChunks').textContent = chunks;
        document.getElementById('kbDocs').textContent = docNames.length;
        document.getElementById('kbAvg').textContent = docNames.length ? Math.round(chunks / docNames.length) : 0;

        if (state) {
            state.className = 'tag ' + (docNames.length ? 'tag-green' : 'tag-orange');
            state.textContent = docNames.length ? '索引就绪' : '待入库';
        }
    }

    /* ================= 分类 + 文档表 =================
       两块共用一份 state：分类卡上的计数、表格里的归属、上传下拉的选项，
       都从同一个 GET /api/kb/categories 渲染，避免出现"卡片说 3 篇、表格 2 行"。 */

    var catList = document.getElementById('catList');
    var catStatus = document.getElementById('catStatus');
    var newCatName = document.getElementById('newCatName');
    var newCatBtn = document.getElementById('newCatBtn');
    var categorySel = document.getElementById('categorySel');
    var docsBody = document.getElementById('docs');
    var docCount = document.getElementById('docCount');
    var totalText = document.getElementById('totalText');
    var filterText = document.getElementById('filterText');

    /* 选择态：勾选 + 彻底删除 */
    var checkAll = document.getElementById('checkAll');
    var purgeBtn = document.getElementById('purgeBtn');
    var pickBadge = document.getElementById('pickBadge');
    var pickCount = document.getElementById('pickCount');
    var purgeModal = document.getElementById('purgeModal');
    var purgeFiles = document.getElementById('purgeFiles');
    var purgeCancel = document.getElementById('purgeCancel');
    var purgeConfirm = document.getElementById('purgeConfirm');
    var purgeTitle = document.getElementById('purgeTitle');
    var docStatus = document.getElementById('docStatus');

    /* 文档详情弹窗：看切分结果 */
    var docModal = document.getElementById('docModal');
    var docModalTitle = document.getElementById('docModalTitle');
    var docModalMeta = document.getElementById('docModalMeta');
    var docChunkList = document.getElementById('docChunkList');

    var state = {
        stats: null,        // {totalChunks, documents:{name:chunks}}
        cats: [],           // [{id,name,docCount,chunkCount,docs[]}]
        uncategorized: null,
        filter: 'all',      // 'all' | 分类 id | 'uncategorized'
        docCat: {},         // 文件名 -> 分类 id（未分类不出现）
        picked: {},         // 文件名 -> true。只允许"看得见的行"被选中，见 renderDocs
        shown: []           // 当前筛选下渲染出来的文档名，用于全选/清理失效选择
    };

    function catById(id) {
        return state.cats.filter(function (c) { return c.id === id; })[0] || null;
    }

    async function loadCategories() {
        var r = await fetch('/api/kb/categories');
        if (!r.ok) throw new Error(await App.readError(r));
        var data = await r.json();

        state.cats = data.categories || [];
        state.uncategorized = data.uncategorized || { docs: [], docCount: 0, chunkCount: 0 };
        state.docCat = {};
        state.cats.forEach(function (c) {
            (c.docs || []).forEach(function (d) { state.docCat[d] = c.id; });
        });

        // 当前筛选的分类被删了，退回"全部"，否则表格会空得莫名其妙
        if (state.filter !== 'all' && state.filter !== 'uncategorized' && !catById(state.filter)) {
            state.filter = 'all';
        }
        renderCats();
        renderCatSelects();
    }

    /* ---------- 分类卡 ---------- */

    function catCard(id, name, docCount, chunkCount, kind) {
        var active = state.filter === id ? ' active' : '';
        // 真实分类才给"重命名/删除"；全部与未分类是虚拟桶，改了没意义
        var acts = kind === 'real'
            ? '<span class="cat-acts">'
                + '<button type="button" class="cat-act" data-act="rename" data-id="' + id + '" title="重命名">改名</button>'
                + '<button type="button" class="cat-act danger" data-act="delete" data-id="' + id + '" title="删除分类">删除</button>'
              + '</span>'
            : '';
        return '<div class="cat-card ' + kind + active + '" data-id="' + id + '" role="button" tabindex="0">'
            + '<div class="cat-top">'
                + '<b class="cat-name" title="' + App.escapeHtml(name) + '">' + App.escapeHtml(name) + '</b>'
                + acts
            + '</div>'
            + '<div class="cat-meta">' + docCount + ' 篇 · ' + chunkCount + ' 片</div>'
            + '</div>';
    }

    function renderCats() {
        var totalDocs = state.cats.reduce(function (s, c) { return s + c.docCount; }, 0)
            + (state.uncategorized.docCount || 0);

        var html = catCard('all', '全部文档', totalDocs,
            (state.stats && state.stats.totalChunks) || 0, 'all');
        state.cats.forEach(function (c) {
            html += catCard(c.id, c.name, c.docCount, c.chunkCount, 'real');
        });
        // 没有未分类文档时不摆这个空桶，省得用户以为可以往里面拖东西
        if ((state.uncategorized.docCount || 0) > 0) {
            html += catCard('uncategorized', '未分类', state.uncategorized.docCount,
                state.uncategorized.chunkCount, 'none');
        }
        catList.innerHTML = html;
    }

    catList.addEventListener('click', async function (e) {
        var actBtn = e.target.closest('.cat-act');
        if (actBtn) {
            e.stopPropagation();
            var id = actBtn.getAttribute('data-id');
            if (actBtn.getAttribute('data-act') === 'rename') return renameCat(id);
            return deleteCat(id);
        }
        var card = e.target.closest('.cat-card');
        if (!card) return;
        state.filter = card.getAttribute('data-id');
        renderCats();
        renderDocs();
    });

    catList.addEventListener('keydown', function (e) {
        if (e.key !== 'Enter' && e.key !== ' ') return;
        var card = e.target.closest('.cat-card');
        if (!card) return;
        e.preventDefault();
        state.filter = card.getAttribute('data-id');
        renderCats();
        renderDocs();
    });

    async function renameCat(id) {
        var c = catById(id);
        if (!c) return;
        var name = prompt('新的分类名称（最多 20 字）', c.name);
        if (name === null || !name.trim() || name.trim() === c.name) return;
        try {
            var r = await fetch('/api/kb/categories/' + encodeURIComponent(id), {
                method: 'PATCH',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name.trim() })
            });
            var j = await r.json();
            if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
            App.setStatus(catStatus, j.message, 'ok');
            await refreshAll();
        } catch (err) {
            App.setStatus(catStatus, '重命名失败：' + err.message, 'err');
        }
    }

    async function deleteCat(id) {
        var c = catById(id);
        if (!c) return;
        var move = false;
        if (c.docCount > 0) {
            // 非空分类不静默清空：先问清楚，用户点取消就什么都不做
            move = confirm('分类「' + c.name + '」下还有 ' + c.docCount
                + ' 篇文档。\n\n确定删除分类？这些文档会转为「未分类」，文档本身与索引都不动。');
            if (!move) return;
        } else if (!confirm('删除空分类「' + c.name + '」？')) {
            return;
        }
        try {
            var r = await fetch('/api/kb/categories/' + encodeURIComponent(id)
                + '?moveDocs=' + (move ? 'true' : 'false'), { method: 'DELETE' });
            var j = await r.json();
            if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
            App.setStatus(catStatus, j.message, 'ok');
            await refreshAll();
        } catch (err) {
            App.setStatus(catStatus, '删除失败：' + err.message, 'err');
        }
    }

    newCatBtn.addEventListener('click', createCat);
    newCatName.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') { e.preventDefault(); createCat(); }
    });

    async function createCat() {
        var name = (newCatName.value || '').trim();
        if (!name) {
            App.setStatus(catStatus, '先填一个分类名称', 'err');
            newCatName.focus();
            return;
        }
        newCatBtn.disabled = true;
        try {
            var r = await fetch('/api/kb/categories', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name })
            });
            var j = await r.json();
            if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
            newCatName.value = '';
            App.setStatus(catStatus, j.message, 'ok');
            await refreshAll();
            // 新建完直接把上传目标切过去：下一步十有八九就是把文件传进这个分类
            categorySel.value = j.id;
        } catch (err) {
            App.setStatus(catStatus, '新建失败：' + err.message, 'err');
        }
        newCatBtn.disabled = false;
    }

    /* ---------- 下拉（上传目标 + 每行改归属） ---------- */

    function optionsHtml(selected) {
        var html = '<option value="">未分类</option>';
        state.cats.forEach(function (c) {
            html += '<option value="' + c.id + '"'
                + (c.id === selected ? ' selected' : '') + '>'
                + App.escapeHtml(c.name) + '</option>';
        });
        return html;
    }

    function renderCatSelects() {
        var keep = categorySel.value;
        categorySel.innerHTML = optionsHtml(keep);
        // 分类被删掉后旧的 selected 会失效，回落到未分类
        if (keep && !catById(keep)) categorySel.value = '';
    }

    /* ---------- 文档表（带分类列） ---------- */

    function renderDocs() {
        var docs = (state.stats && state.stats.documents) || {};
        var all = Object.entries(docs);
        var shown = state.filter === 'all'
            ? all
            : all.filter(function (kv) {
                var cat = state.docCat[kv[0]] || 'uncategorized';
                return cat === state.filter;
            });

        var totalChunks = all.reduce(function (s, kv) { return s + (kv[1] || 0); }, 0) || 1;
        var sum = shown.reduce(function (s, kv) { return s + (kv[1] || 0); }, 0);

        // 选择只对"当前看得见的行"有效：筛选换了、文档被删了，旧选择必须丢掉，
        // 否则会出现"我明明只看到 2 篇，却删掉了 5 篇"
        var visible = {};
        shown.forEach(function (kv) { visible[kv[0]] = true; });
        Object.keys(state.picked).forEach(function (name) {
            if (!visible[name]) delete state.picked[name];
        });
        state.shown = Object.keys(visible);

        filterText.textContent = state.filter === 'all'
            ? '显示全部'
            : '只看「' + (state.filter === 'uncategorized' ? '未分类'
                : (catById(state.filter) || {}).name || '已删除的分类') + '」';

        if (!shown.length) {
            docsBody.innerHTML = '<tr><td colspan="7" class="empty-cell">'
                + (state.filter === 'all'
                    ? '索引为空，先上传一份文档'
                    : '这个分类下还没有文档，上传时选它，或在表格里改归属')
                + '</td></tr>';
        } else {
            docsBody.innerHTML = shown.map(function (kv) {
                var name = kv[0], n = kv[1] || 0;
                var pct = Math.round((n / totalChunks) * 100);
                var cat = state.docCat[name] || '';
                var on = !!state.picked[name];
                return '<tr' + (on ? ' class="picked"' : '') + '>'
                    + '<td class="c-check"><input type="checkbox" class="doc-check"'
                        + (on ? ' checked' : '') + ' data-name="' + App.escapeHtml(name) + '"'
                        + ' aria-label="选择 ' + App.escapeHtml(name) + '"></td>'
                    + '<td class="c-type"><span class="tag tag-gray">' + App.typeBadge(name) + '</span></td>'
                    + '<td class="name">' + App.escapeHtml(name) + '</td>'
                    + '<td class="c-cat"><select class="cat-select doc-cat" data-name="'
                        + App.escapeHtml(name) + '">' + optionsHtml(cat) + '</select></td>'
                    + '<td class="num c-num">' + n + ' 片</td>'
                    + '<td class="c-share"><div class="share"><span class="bar">'
                        + '<i style="width:' + pct + '%"></i></span><span>' + pct + '%</span></div></td>'
                    + '<td><button type="button" class="btn-link doc-view" data-name="'
                        + App.escapeHtml(name) + '">查看</button> '
                        + '<button type="button" class="btn-link danger doc-del" data-name="'
                        + App.escapeHtml(name) + '">移除</button></td>'
                    + '</tr>';
            }).join('');
        }

        syncPick();

        docCount.textContent = shown.length + ' / ' + all.length + ' 个文档';
        totalText.textContent = state.filter === 'all'
            ? '索引 ' + totalChunks + ' 片'
            : '筛选出 ' + sum + ' 片 · 全库 ' + totalChunks + ' 片';
    }

    /* ---------- 勾选 + 彻底删除 ----------
       为什么单独做一个"选中后彻底删除"，而不是给每行的"移除"加个确认：
       「移除」只摘索引、源文件留着，重启或重新上传会回来，属于可逆操作；
       「彻底删除」删源文件 + 索引 + 分类归属，不可逆。后果差这么远，界面上就应该是两个入口。
       选择范围也只认当前筛选下看得见的行，避免"只看到 2 篇却删了 5 篇"。 */

    function syncPick() {
        var n = Object.keys(state.picked).length;
        pickCount.textContent = n;
        pickBadge.hidden = n === 0;
        purgeBtn.disabled = n === 0;

        var total = state.shown.length;
        var on = state.shown.filter(function (x) { return state.picked[x]; }).length;
        checkAll.disabled = total === 0;
        checkAll.checked = total > 0 && on === total;
        checkAll.indeterminate = on > 0 && on < total;
    }

    docsBody.addEventListener('click', async function (e) {
        var view = e.target.closest('.doc-view');
        if (!view) return;
        var name = view.getAttribute('data-name');
        docModalTitle.textContent = name;
        docModalMeta.textContent = '读取中…';
        docChunkList.innerHTML = '<p class="empty-cell">加载中…</p>';
        docModal.hidden = false;
        try {
            var r = await fetch('/api/kb/documents/' + encodeURIComponent(name));
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            var catName = d.categoryId === 'uncategorized'
                ? '未分类'
                : ((catById(d.categoryId) || {}).name || d.categoryId);
            docModalMeta.textContent = '分类：' + catName + ' · ' + d.chunks + ' 片 · 源文件'
                + (d.fileExists ? '在磁盘上' : '已不在磁盘');
            var items = d.items || [];
            docChunkList.innerHTML = items.length
                ? items.map(function (c) {
                    return '<div class="chunk">'
                        + '<div class="chunk-head"><b>#' + c.seq + '</b>'
                        + '<span>' + c.chars + ' 字</span>'
                        + '<span class="mono">' + App.escapeHtml(c.id) + '</span></div>'
                        + '<pre>' + App.escapeHtml(c.text || '') + '</pre>'
                        + '</div>';
                }).join('')
                : '<p class="empty-cell">这篇文档没有任何片段</p>';
        } catch (err) {
            docModalMeta.textContent = '';
            docChunkList.innerHTML = '<p class="empty-cell">读取失败：'
                + App.escapeHtml(err.message) + '</p>';
        }
    });

    document.getElementById('docModalClose').addEventListener('click', function () {
        docModal.hidden = true;
    });
    docModal.addEventListener('click', function (e) {
        if (e.target === docModal) docModal.hidden = true;
    });

    docsBody.addEventListener('change', function (e) {
        var box = e.target.closest('.doc-check');
        if (!box) return;
        var name = box.getAttribute('data-name');
        if (box.checked) state.picked[name] = true;
        else delete state.picked[name];
        var row = box.closest('tr');
        if (row) row.classList.toggle('picked', box.checked);
        syncPick();
    });

    checkAll.addEventListener('change', function () {
        state.picked = {};
        if (checkAll.checked) {
            state.shown.forEach(function (name) { state.picked[name] = true; });
        }
        renderDocs();
    });

    purgeBtn.addEventListener('click', function () {
        var names = Object.keys(state.picked);
        if (!names.length) return;
        purgeTitle.textContent = names.length === 1 ? '彻底删除这篇文档？' : '彻底删除这 ' + names.length + ' 篇文档？';
        purgeFiles.textContent = names.length === 1
            ? names[0]
            : names.length + ' 篇：' + names.join('、');
        purgeConfirm.disabled = false;
        purgeConfirm.textContent = '彻底删除';
        purgeModal.hidden = false;
        purgeConfirm.focus();
    });

    function closePurge() {
        purgeModal.hidden = true;
    }

    purgeCancel.addEventListener('click', closePurge);
    // 点遮罩关、按 Esc 关：都是"我改主意了"，不该有副作用
    purgeModal.addEventListener('click', function (e) {
        if (e.target === purgeModal) closePurge();
    });
    document.addEventListener('keydown', function (e) {
        if (e.key === 'Escape' && !purgeModal.hidden) closePurge();
    });

    purgeConfirm.addEventListener('click', async function () {
        var names = Object.keys(state.picked);
        if (!names.length) return;

        purgeConfirm.disabled = true;
        purgeConfirm.textContent = '删除中…';
        App.setStatus(docStatus, '正在删除 ' + names.length + ' 篇…');

        var ok = [], fail = [];
        // 逐篇删：删一篇是一次"删索引 + 改 manifest + 重刷 BM25"，并发跑只会互相覆盖
        for (var i = 0; i < names.length; i++) {
            var name = names[i];
            try {
                var r = await fetch('/api/kb/documents/' + encodeURIComponent(name) + '?deleteFile=true',
                    { method: 'DELETE' });
                var j = await r.json();
                if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
                ok.push(name);
            } catch (err) {
                fail.push(name + '（' + err.message + '）');
            }
        }

        closePurge();
        state.picked = {};
        await refreshAll();
        // 表格之外还有两处数字：顶部指标卡和左侧栏，都要跟着变，否则同一页出现 250 和 251
        loadKpis();
        if (typeof App.hydrateSidebar === 'function') App.hydrateSidebar();

        if (fail.length) {
            App.setStatus(docStatus, '部分失败：' + fail.join('；'), 'err');
        } else {
            App.setStatus(docStatus, '已彻底删除 ' + ok.length + ' 篇（源文件与索引都已移除）', 'ok');
        }
    });

    // 表格里改归属：只改标签，不重跑解析
    docsBody.addEventListener('change', async function (e) {
        var sel = e.target.closest('.doc-cat');
        if (!sel) return;
        var name = sel.getAttribute('data-name');
        sel.disabled = true;
        try {
            var r = await fetch('/api/kb/categories/assign', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name, categoryId: sel.value || 'uncategorized' })
            });
            var j = await r.json();
            if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
            App.setStatus(catStatus, name + ' → ' + j.categoryName, 'ok');
            await refreshAll();
        } catch (err) {
            App.setStatus(catStatus, '改归属失败：' + err.message, 'err');
            sel.disabled = false;
        }
    });

    /* ---------- 一次拉齐：统计 + 分类，再统一重绘 ---------- */

    async function refreshAll() {
        var s = await App.fetchStats();
        if (!s) {
            docCount.textContent = '索引不可用';
            return;
        }
        state.stats = s;
        await loadCategories();
        renderDocs();
    }

    // upload.js 在"上传完成 / 移除文档"后会调它，保证分类计数和表格同一帧刷新
    window.renderDocList = async function (stats) {
        state.stats = stats;
        try {
            await loadCategories();
        } catch (err) {
            App.setStatus(catStatus, '分类读取失败：' + err.message, 'err');
        }
        renderDocs();
    };

    loadKpis();
    refreshAll();

    /* ---------- 审计：最近问答流水 ---------- */

    var auditRows = document.getElementById('auditRows');

    function stepChain(steps) {
        return (steps || []).map(function (st) {
            return '<span style="color:#6b7a90">' + App.escapeHtml(st.name) + '</span>'
                + ' ' + Math.round(st.ms || 0);
        }).join(' · ') || '--';
    }

    async function loadAudit() {
        try {
            var list = await (await fetch('/api/trace/recent?limit=8')).json();
            if (!list || !list.length) {
                auditRows.innerHTML = '<tr><td colspan="4" class="empty-cell">还没有请求记录，去问答工作台问一句</td></tr>';
                return;
            }
            auditRows.innerHTML = list.map(function (t) {
                return '<tr>'
                    + '<td class="name">' + App.escapeHtml(t.q || '') + '</td>'
                    + '<td class="num">' + Math.round(t.totalMs || 0) + 'ms</td>'
                    + '<td class="num">' + ((t.steps || []).length) + '</td>'
                    + '<td style="font-size:12px">' + stepChain(t.steps) + '</td>'
                    + '</tr>';
            }).join('');
        } catch (e) {
            auditRows.innerHTML = '<tr><td colspan="4" class="empty-cell">流水读取失败：'
                + App.escapeHtml(e.message) + '</td></tr>';
        }
    }

    loadAudit();
    setInterval(loadAudit, 20000);
});