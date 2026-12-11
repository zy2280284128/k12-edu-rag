/* 运营与评测页脚本
   五块内容各自独立拉数据，一块失败不拖累其它块 —— 这是运维页的基本素养：
   接口挂了要能看到"哪一块挂了"，而不是整页白屏。

   接口：
   GET  /api/kb/debug/retrieve?q=&sources=   命中率分析
   GET  /api/kb/flags                        当前开关
   GET  /api/eval/status | agent/status | fc/status
   POST /api/eval/run | /agent | /fc
   GET  /api/trace/recent?limit=
   GET  /api/prompt/list | POST /api/prompt/reload
   GET  /api/kb/stats                        索引概况
   localStorage rag.feedback.v1              本机反馈（问答页写入） */

document.addEventListener('DOMContentLoaded', function () {
    var App = window.App;
    var esc = App.escapeHtml;

    /* ================= 页内锚点导航 ================= */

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

    if (location.hash) setActive(location.hash.slice(1));

    /* 滚动时高亮：用"最后一个越过视口上沿的区块"判断，
   比 IntersectionObserver 更符合直觉（IO 会在两块同时可见时来回跳）。 */
    var sectionIds = ['hit', 'eval', 'trace', 'cache', 'version', 'maint', 'fill'];
    var ticking = false;

    function syncActive() {
        var line = window.scrollY + 160;
        var current = sectionIds[0];
        sectionIds.forEach(function (id) {
            var el = document.getElementById(id);
            if (el && el.getBoundingClientRect().top + window.scrollY <= line) current = id;
        });
        // 触底时最后一块往往很短、顶不到高亮线，强制高亮它，避免点"知识补全"后还停在上一个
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
    // 带 #anchor 打开时浏览器会自己滚一次，滚完再校正一次高亮
    setTimeout(syncActive, 300);

    /* ================= 命中率分析 ================= */

    var hitQ = document.getElementById('hitQ');
    var hitBtn = document.getElementById('hitBtn');
    var hitStatus = document.getElementById('hitStatus');
    var hitCols = document.getElementById('hitCols');

    function renderHits(box, countEl, list, scoreKey) {
        countEl.textContent = (list || []).length + ' 条';
        if (!list || !list.length) {
            box.innerHTML = '<div class="empty-cell">没有召回，检查文档是否入库或换个说法</div>';
            return;
        }
        box.innerHTML = list.map(function (h, i) {
            var score = scoreKey === 'similarity'
                ? (typeof h.similarity === 'number' ? h.similarity.toFixed(3) : '--')
                : (typeof h.score === 'number' ? h.score.toFixed(3) : '--');
            return '<div class="hit-item">'
                + '<div class="hi-top">'
                + '<span class="hi-rank">' + (i + 1) + '</span>'
                + '<span class="hi-src" title="' + esc(h.source) + '">' + esc(h.source)
                + (h.seq != null ? ' #' + h.seq : '') + '</span>'
                + '<span class="hi-score">' + score + '</span>'
                + '</div>'
                + '<div class="prev">' + esc(h.preview || '') + '</div>'
                + '</div>';
        }).join('');
    }

    async function runHit() {
        var q = hitQ.value.trim();
        if (!q) {
            App.setStatus(hitStatus, '先输入一个问题', 'warn');
            hitQ.focus();
            return;
        }
        hitBtn.disabled = true;
        App.setStatus(hitStatus, '检索中…');

        try {
            var r = await fetch('/api/kb/debug/retrieve?q=' + encodeURIComponent(q));
            if (!r.ok) throw new Error(await App.readError(r));
            var d = await r.json();

            hitCols.hidden = false;
            renderHits(document.getElementById('hvBody'), document.getElementById('hvCount'), d.vector, 'similarity');
            renderHits(document.getElementById('hbBody'), document.getElementById('hbCount'), d.bm25, 'score');
            renderHits(document.getElementById('hfBody'), document.getElementById('hfCount'), d.fused, 'score');
            paintFlags(d.hybridEnabled, d.rerankEnabled);

            App.setStatus(hitStatus,
                '完成 · 向量 ' + (d.vector || []).length + ' / BM25 ' + (d.bm25 || []).length
                + ' / 融合 ' + (d.fused || []).length, 'ok');
        } catch (e) {
            App.setStatus(hitStatus, '检索失败：' + e.message, 'err');
        } finally {
            hitBtn.disabled = false;
        }
    }

    function paintFlags(hybrid, rerank) {
        var h = document.getElementById('flagHybrid');
        var r = document.getElementById('flagRerank');
        if (h) { h.textContent = hybrid ? '开' : '关'; h.style.color = hybrid ? 'var(--ok)' : 'var(--muted)'; }
        if (r) { r.textContent = rerank ? '开' : '关'; r.style.color = rerank ? 'var(--ok)' : 'var(--muted)'; }
    }

    async function loadFlags() {
        try {
            var r = await fetch('/api/kb/flags');
            var d = await r.json();
            // 这个接口用的是短键 hybrid / rerank，历史版本叫过 *Enabled，两种都认
            paintFlags(d.hybrid !== undefined ? d.hybrid : d.hybridEnabled,
                d.rerank !== undefined ? d.rerank : d.rerankEnabled);
        } catch (e) { /* 开关读不到不影响检索 */ }
    }

    hitBtn.addEventListener('click', runHit);
    hitQ.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') { e.preventDefault(); runHit(); }
    });
    document.getElementById('flagRefresh').addEventListener('click', loadFlags);
    loadFlags();

    /* ================= 效果评测 ================= */

    var evalRows = document.getElementById('evalRows');
    var evalStatus = document.getElementById('evalStatus');
    var progWrap = document.getElementById('progWrap');
    var progBar = document.getElementById('progBar');
    var progText = document.getElementById('progText');
    var evalNotes = document.getElementById('evalNotes');

    function pct(x) {
        return typeof x === 'number' ? (x * 100).toFixed(0) + '%' : '--';
    }

    function renderReports(reps) {
        if (!reps || !reps.length) {
            evalRows.innerHTML = '<tr><td colspan="7" class="empty-cell">还没有本轮结果，点上面的按钮跑一轮（约 6~10 分钟）</td></tr>';
            return;
        }
        // 正确率最高的那格标绿：一眼能看出"哪个组合赢"
        var best = Math.max.apply(null, reps.map(function (x) { return x.correct || 0; }));

        evalRows.innerHTML = reps.map(function (r) {
            var win = (r.correct || 0) === best && best > 0;
            return '<tr>'
                + '<td class="name">' + esc(r.variant)
                + ' <span class="tag ' + (r.hybrid ? 'tag-blue' : 'tag-gray') + '">混合'
                + (r.hybrid ? '开' : '关') + '</span>'
                + ' <span class="tag ' + (r.rerank ? 'tag-green' : 'tag-gray') + '">重排'
                + (r.rerank ? '开' : '关') + '</span></td>'
                + '<td class="num">' + pct(r.recall) + '</td>'
                + '<td class="num' + (win ? ' best' : '') + '">' + pct(r.correct) + '</td>'
                + '<td class="num">' + pct(r.faithful) + '</td>'
                + '<td class="num">' + pct(r.noAnswer) + '</td>'
                + '<td class="num">' + Math.round(r.p95 || 0) + 'ms</td>'
                + '<td class="num">' + Math.round(r.avgMs || 0) + 'ms</td>'
                + '</tr>';
        }).join('');
    }

    function renderNotes(cards) {
        evalNotes.innerHTML = cards.map(function (c) {
            return '<div class="note-card"><b>' + esc(c.title) + '</b>'
                + '<span>' + esc(c.text || '') + '</span>'
                + (c.path ? '<span class="mono">' + esc(c.path) + '</span>' : '')
                + '</div>';
        }).join('');
    }

    function progress(d) {
        if (!d.total) {
            progWrap.hidden = true;
            return;
        }
        var p = Math.round((d.done / d.total) * 100);
        progWrap.hidden = false;
        progBar.style.width = p + '%';
        progText.textContent = d.done + '/' + d.total + ' · ' + p + '%';
    }

    var pollTimer = null;

    async function loadEval() {
        try {
            var d = await (await fetch('/api/eval/status')).json();
            renderReports(d.reports);
            progress(d);

            var cards = [];
            if (d.status === 'RUNNING') {
                App.setStatus(evalStatus, '四组消融进行中…');
            } else if (d.status === 'FAILED') {
                App.setStatus(evalStatus, '失败：' + (d.error || '未知错误'), 'err');
            } else if (d.status === 'DONE') {
                App.setStatus(evalStatus, '四组消融已完成', 'ok');
            }
            if (d.reportPath) {
                cards.push({ title: '四组消融报告', text: '结果已落盘，可直接当面试材料', path: d.reportPath });
            }

            var a = await (await fetch('/api/eval/agent/status')).json();
            var f = await (await fetch('/api/eval/fc/status')).json();

            cards.push({
                title: '多跳 Agent',
                text: a.status === 'DONE' ? '已完成 ' + (a.done || 0) + '/' + (a.total || 0)
                    : a.status === 'RUNNING' ? '进行中 ' + (a.done || 0) + '/' + (a.total || 0)
                    : (a.status === 'FAILED' ? '失败：' + (a.error || '') : '未跑'),
                path: a.reportPath || ''
            });
            cards.push({
                title: '三向对照',
                text: f.status === 'DONE' ? '已完成 ' + (f.done || 0) + '/' + (f.total || 0)
                    : f.status === 'RUNNING' ? '进行中 ' + (f.done || 0) + '/' + (f.total || 0)
                    : (f.status === 'FAILED' ? '失败：' + (f.error || '') : '未跑'),
                path: f.reportPath || ''
            });
            renderNotes(cards);

            var running = d.status === 'RUNNING' || a.status === 'RUNNING' || f.status === 'RUNNING';
            if (running && !pollTimer) {
                pollTimer = setInterval(loadEval, 5000);
            } else if (!running && pollTimer) {
                clearInterval(pollTimer);
                pollTimer = null;
            }
        } catch (e) {
            App.setStatus(evalStatus, '状态读取失败：' + e.message, 'err');
        }
    }

    async function startEval(url, btn, label) {
        btn.disabled = true;
        App.setStatus(evalStatus, label + '已启动，页面会自动刷新进度');
        try {
            var r = await fetch(url, { method: 'POST' });
            var d = await r.json();
            if (d.status === 'ALREADY_RUNNING') {
                App.setStatus(evalStatus, d.message || '已有一轮在跑', 'warn');
            }
        } catch (e) {
            App.setStatus(evalStatus, '启动失败：' + e.message, 'err');
        } finally {
            btn.disabled = false;
            setTimeout(loadEval, 800);
        }
    }

    document.getElementById('runEval').addEventListener('click', function (e) {
        startEval('/api/eval/run', e.currentTarget, '四组消融');
    });
    document.getElementById('runAgent').addEventListener('click', function (e) {
        startEval('/api/eval/agent', e.currentTarget, '多跳对照');
    });
    document.getElementById('runFc').addEventListener('click', function (e) {
        startEval('/api/eval/fc', e.currentTarget, '三向对照');
    });

    loadEval();

    /* ================= 差评归因 ================= */

    var fbRows = document.getElementById('fbRows');
    var fbHint = document.getElementById('fbHint');
    var traceRows = document.getElementById('traceRows');

    function loadFeedback() {
        var list = [];
        try { list = JSON.parse(localStorage.getItem('rag.feedback.v1') || '[]') || []; } catch (e) { list = []; }

        if (!list.length) {
            fbRows.innerHTML = '<tr><td colspan="4" class="empty-cell">还没有反馈记录</td></tr>';
            fbHint.textContent = '问答页点踩的条目会出现在这里';
            return;
        }

        var down = list.filter(function (x) { return x.vote === 'down'; }).length;
        fbHint.textContent = '共 ' + list.length + ' 条，其中差评 ' + down + ' 条（存在本浏览器）';

        fbRows.innerHTML = list.slice(0, 20).map(function (f) {
            var t = new Date(f.ts || Date.now());
            var hh = ('0' + t.getHours()).slice(-2) + ':' + ('0' + t.getMinutes()).slice(-2);
            var day = (t.getMonth() + 1) + '-' + t.getDate();
            return '<tr>'
                + '<td>' + (f.vote === 'down'
                    ? '<span class="tag tag-red">差评</span>'
                    : '<span class="tag tag-green">好评</span>') + '</td>'
                + '<td class="name">' + esc(f.q || '') + '</td>'
                + '<td>' + (f.scope ? '<span class="tag tag-blue">' + esc(f.scope) + '</span>' : '全部') + '</td>'
                + '<td class="num">' + day + ' ' + hh + '</td>'
                + '</tr>';
        }).join('');
    }

    function stepChain(steps) {
        return (steps || []).map(function (s) {
            return '<span style="color:#6b7a90">' + esc(s.name) + '</span>'
                + ' ' + Math.round(s.ms || 0);
        }).join(' · ') || '--';
    }

    async function loadTrace() {
        try {
            var r = await fetch('/api/trace/recent?limit=15');
            var list = await r.json();
            if (!list || !list.length) {
                traceRows.innerHTML = '<tr><td colspan="4" class="empty-cell">还没有请求记录，去问答页问一句</td></tr>';
                return;
            }
            traceRows.innerHTML = list.map(function (t) {
                return '<tr>'
                    + '<td class="name">' + esc(t.q || '') + '</td>'
                    + '<td class="num">' + Math.round(t.totalMs || 0) + 'ms</td>'
                    + '<td class="num">' + ((t.steps || []).length) + '</td>'
                    + '<td style="font-size:12px">' + stepChain(t.steps) + '</td>'
                    + '</tr>';
            }).join('');
        } catch (e) {
            traceRows.innerHTML = '<tr><td colspan="4" class="empty-cell">流水读取失败：'
                + esc(e.message) + '</td></tr>';
        }
    }

    loadFeedback();
    loadTrace();
    setInterval(loadTrace, 15000);

    /* 服务端反馈统计：localStorage 那份是"这台机器"，这里才是全站 */
    async function loadFeedbackStats() {
        var grid = document.getElementById('fbSrvGrid');
        var rows = document.getElementById('fbSrvRows');
        if (!grid) return;
        try {
            var d = await (await fetch('/api/chat/feedback/stats?days=30')).json();
            var rate = d.total ? Math.round((d.up / d.total) * 100) : 0;
            grid.innerHTML = ''
                + '<div class="kv-box"><div class="k">好评</div><div class="v">' + (d.up || 0) + '<small>条</small></div></div>'
                + '<div class="kv-box"><div class="k">差评</div><div class="v">' + (d.down || 0) + '<small>条</small></div></div>'
                + '<div class="kv-box"><div class="k">好评率</div><div class="v">' + rate + '<small>%</small></div></div>'
                + '<div class="kv-box"><div class="k">总反馈</div><div class="v">' + (d.total || 0) + '<small>条</small></div></div>';

            var down = d.recentDown || [];
            if (!down.length) {
                rows.innerHTML = '<tr><td colspan="3" class="empty-cell">近 30 天没有差评</td></tr>';
                return;
            }
            rows.innerHTML = down.map(function (x) {
                return '<tr>'
                    + '<td class="name">' + esc(x.question || '') + '</td>'
                    + '<td style="font-size:12px;color:#6b7a90">' + esc(x.comment || '--') + '</td>'
                    + '<td style="font-size:11px;color:#8b98ab">' + esc(x.conversationId || '--') + '</td>'
                    + '</tr>';
            }).join('');
        } catch (e) {
            grid.innerHTML = '<div class="kv-box"><div class="k">反馈</div><div class="v">不可用</div></div>';
        }
    }
    loadFeedbackStats();

    /* ================= 答案缓存 ================= */

    var cacheGrid = document.getElementById('cacheGrid');
    var cacheStatus = document.getElementById('cacheStatus');
    var warmQs = document.getElementById('warmQs');

    async function loadCache() {
        try {
            var d = await (await fetch('/api/chat/cache/stats')).json();
            function kv(k, v) {
                return '<div class="kv-box"><div class="k">' + k + '</div><div class="v">' + v + '</div></div>';
            }
            cacheGrid.innerHTML = ''
                + kv('缓存开关', d.enabled === false ? '关' : '开')
                + kv('条目', (d.entries || 0) + '<small>条</small>')
                + kv('命中累计', (d.hits || 0) + '<small>次</small>')
                + kv('TTL', (d.ttlMinutes || '--') + '<small>分钟</small>');
            if (d.error) App.setStatus(cacheStatus, '统计异常：' + d.error, 'err');
        } catch (e) {
            cacheGrid.innerHTML = '<div class="kv-box"><div class="k">缓存</div><div class="v">不可用</div></div>';
        }
    }

    document.getElementById('cacheRefresh').addEventListener('click', function () { loadCache(); });

    document.getElementById('cacheWarm').addEventListener('click', async function (e) {
        var btn = e.currentTarget;
        var raw = (warmQs.value || '').split('\n').map(function (s) { return s.trim(); })
            .filter(function (s) { return s; });
        if (!raw.length) {
            App.setStatus(cacheStatus, '先填几条要预热的问题（一行一条）', 'warn');
            return;
        }
        btn.disabled = true;
        App.setStatus(cacheStatus, '已提交 ' + raw.length + ' 条，后台逐题生成…');
        try {
            var r = await fetch('/api/chat/cache/warm', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ questions: raw })
            });
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            App.setStatus(cacheStatus, d.message || ('已启动 ' + d.count + ' 条'), 'ok');
        } catch (err) {
            App.setStatus(cacheStatus, '启动失败：' + err.message, 'err');
        } finally {
            btn.disabled = false;
            setTimeout(loadCache, 3000);
        }
    });

    document.getElementById('cacheClear').addEventListener('click', async function () {
        if (!confirm('清空全部答案缓存？下次提问会重新生成（本地模型每题 20~80s）。')) return;
        try {
            var r = await fetch('/api/chat/cache', { method: 'DELETE' });
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            App.setStatus(cacheStatus, '已清空 ' + (d.removed || 0) + ' 条', 'ok');
            loadCache();
        } catch (err) {
            App.setStatus(cacheStatus, '清空失败：' + err.message, 'err');
        }
    });

    /* ================= 引用校验 ================= */

    document.getElementById('verifyBtn').addEventListener('click', async function () {
        var answer = document.getElementById('verifyAnswer').value.trim();
        var out = document.getElementById('verifyOut');
        var st = document.getElementById('verifyStatus');
        if (!answer) {
            App.setStatus(st, '先粘一段答案', 'warn');
            return;
        }
        var snips = document.getElementById('verifySnips').value.split('\n')
            .map(function (line) { return line.trim(); })
            .filter(function (line) { return line; })
            .map(function (line) {
                var i = line.indexOf('|');
                return i < 0
                    ? { source: '手动输入', text: line }
                    : { source: line.slice(0, i).trim(), text: line.slice(i + 1).trim() };
            });
        if (!snips.length) {
            App.setStatus(st, '至少要有一行引用片段（来源|原文）', 'warn');
            return;
        }
        App.setStatus(st, '校验中…');
        try {
            var r = await fetch('/api/chat/verify', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ answer: answer, citations: snips })
            });
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            var rate = typeof d.score === 'number' ? Math.round(d.score * 100) : (d.passRate != null ? Math.round(d.passRate * 100) : null);
            out.hidden = false;
            out.innerHTML = '<div class="verify-head">'
                + '<span class="tag ' + (rate === 100 ? 'tag-green' : (rate === 0 ? 'tag-red' : 'tag-orange')) + '">'
                + (rate == null ? '已校验' : '覆盖率 ' + rate + '%') + '</span>'
                + '<span class="hint">' + esc(JSON.stringify(d).slice(0, 300)) + '</span></div>';
            App.setStatus(st, '完成', 'ok');
        } catch (err) {
            App.setStatus(st, '校验失败：' + err.message, 'err');
        }
    });

    /* ================= 知识库运维 ================= */

    async function loadFlags() {
        try {
            var d = await (await fetch('/api/kb/flags')).json();
            if (typeof d.bm25Weight === 'number') document.getElementById('bm25W').value = d.bm25Weight;
        } catch (e) { /* flags 挂了不影响其它块 */ }
    }
    loadFlags();
    loadCache();

    document.getElementById('bm25Btn').addEventListener('click', async function (e) {
        var btn = e.currentTarget;
        var st = document.getElementById('bm25Status');
        var w = parseFloat(document.getElementById('bm25W').value);
        if (isNaN(w) || w < 0 || w > 1) {
            App.setStatus(st, '权重需在 0—1 之间', 'warn');
            return;
        }
        btn.disabled = true;
        try {
            var r = await fetch('/api/kb/bm25-weight?w=' + w, { method: 'POST' });
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            App.setStatus(st, '已应用：BM25 权重 ' + w, 'ok');
        } catch (err) {
            App.setStatus(st, '设置失败：' + err.message, 'err');
        } finally {
            btn.disabled = false;
        }
    });

    document.getElementById('syncBtn').addEventListener('click', async function (e) {
        var btn = e.currentTarget;
        var st = document.getElementById('syncStatus');
        var input = document.getElementById('syncFile');
        if (!input.files || !input.files.length) {
            App.setStatus(st, '先选一个文件', 'warn');
            return;
        }
        var fd = new FormData();
        fd.append('file', input.files[0]);
        fd.append('force', document.getElementById('syncForce').checked ? 'true' : 'false');
        btn.disabled = true;
        App.setStatus(st, '同步中，解析 + 向量化需要时间…');
        try {
            var r = await fetch('/api/kb/upload-sync', { method: 'POST', body: fd });
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            App.setStatus(st, '完成：' + (d.chunks || 0) + ' 片 · ' + (d.message || ''), 'ok');
            loadIndex();
            loadCache();
        } catch (err) {
            App.setStatus(st, '同步失败：' + err.message, 'err');
        } finally {
            btn.disabled = false;
        }
    });

    document.getElementById('clearKbBtn').addEventListener('click', async function () {
        var st = document.getElementById('clearKbStatus');
        if (!confirm('清空全部索引？片段和向量都会删除，重建需要重新向量化。')) return;
        if (!confirm('再确认一次：真的清空？')) return;
        try {
            var r = await fetch('/api/kb/clear', { method: 'POST' });
            var d = await r.json();
            if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
            App.setStatus(st, '已删除 ' + (d.removed || 0) + ' 片', 'ok');
            loadIndex();
            loadCache();
        } catch (err) {
            App.setStatus(st, '清空失败：' + err.message, 'err');
        }
    });

    /* ================= 版本与更新 ================= */

    var promptRows = document.getElementById('promptRows');

    async function loadPrompts() {
        try {
            var list = await (await fetch('/api/prompt/list')).json();
            if (!list || !list.length) {
                promptRows.innerHTML = '<tr><td colspan="4" class="empty-cell">没有找到模板文件</td></tr>';
                return;
            }
            promptRows.innerHTML = list.map(function (p) {
                return '<tr>'
                    + '<td class="name">' + esc(p.key) + '</td>'
                    + '<td><span class="tag tag-blue">' + esc(p.version || '-') + '</span></td>'
                    + '<td class="num">' + (p.chars || 0) + '</td>'
                    + '<td style="font-size:12px;color:#6b7a90">' + esc(p.firstLine || '') + '</td>'
                    + '</tr>';
            }).join('');
        } catch (e) {
            promptRows.innerHTML = '<tr><td colspan="4" class="empty-cell">读取失败：' + esc(e.message) + '</td></tr>';
        }
    }

    document.getElementById('reloadPrompt').addEventListener('click', async function (e) {
        var btn = e.currentTarget;
        btn.disabled = true;
        btn.textContent = '加载中…';
        try {
            var r = await fetch('/api/prompt/reload', { method: 'POST' });
            var d = await r.json();
            btn.textContent = '已加载 ' + (d.count || 0) + ' 个';
            loadPrompts();
        } catch (err) {
            btn.textContent = '重试';
        } finally {
            setTimeout(function () {
                btn.disabled = false;
                btn.textContent = '重新加载';
            }, 1500);
        }
    });

    async function loadIndex() {
        var grid = document.getElementById('idxGrid');
        var s = await App.fetchStats();
        if (!s) {
            grid.innerHTML = '<div class="kv-box"><div class="k">索引</div><div class="v">不可用</div></div>';
            return;
        }
        var docs = Object.keys(s.documents || {}).length;
        var chunks = s.totalChunks || 0;
        var avg = docs ? Math.round(chunks / docs) : 0;
        grid.innerHTML = ''
            + '<div class="kv-box"><div class="k">已索引片段</div><div class="v">' + chunks + '<small>片</small></div></div>'
            + '<div class="kv-box"><div class="k">文档数量</div><div class="v">' + docs + '<small>个</small></div></div>'
            + '<div class="kv-box"><div class="k">平均每篇</div><div class="v">' + avg + '<small>片</small></div></div>'
            + '<div class="kv-box"><div class="k">片段切分</div><div class="v" style="font-size:13px">800 / 重叠 350</div></div>';
    }

    loadPrompts();
    loadIndex();

    /* ================= 页脚 ================= */

    var foot = document.getElementById('footText');
    if (foot) foot.textContent = '运营闭环 · 检索 → 评测 → 归因 → 补全';
});