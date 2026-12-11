/* 入库页脚本：上传 -> 轮询任务进度 -> 展示索引 -> 支持移除
   接口：POST /api/kb/upload（异步，返回 taskId）
        GET  /api/kb/tasks/{id}
        GET  /api/kb/stats
        DELETE /api/kb/documents/{name} */

document.addEventListener('DOMContentLoaded', function () {
    var App = window.App;

    var dropZone = document.getElementById('dropZone');
    var fileInput = document.getElementById('fileInput');
    var uploadBtn = document.getElementById('uploadBtn');
    var fileName = document.getElementById('fileName');
    var uploadStatus = document.getElementById('uploadStatus');
    var progressWrap = document.getElementById('progressWrap');
    var bar = document.getElementById('bar');
    var progressText = document.getElementById('progressText');
    var docs = document.getElementById('docs');
    var docCount = document.getElementById('docCount');
    var totalText = document.getElementById('totalText');

    var selectedFile = null;
    var uploading = false;

    /* ---------- 选择文件 ---------- */

    function chooseFile() {
        if (uploading) return;
        fileInput.click();
    }

    dropZone.addEventListener('click', chooseFile);
    dropZone.addEventListener('keydown', function (e) {
        if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); chooseFile(); }
    });

    fileInput.addEventListener('change', function () {
        setFile(fileInput.files[0] || null);
    });

    function fmtSize(bytes) {
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(0) + ' KB';
        return (bytes / 1024 / 1024).toFixed(1) + ' MB';
    }

    function setFile(f) {
        selectedFile = f;
        fileName.textContent = f ? f.name + ' · ' + fmtSize(f.size) : '未选择文件';
        fileName.title = f ? f.name : '';
    }

    ['dragenter', 'dragover'].forEach(function (ev) {
        dropZone.addEventListener(ev, function (e) {
            e.preventDefault();
            dropZone.classList.add('drag');
        });
    });
    ['dragleave', 'drop'].forEach(function (ev) {
        dropZone.addEventListener(ev, function (e) {
            e.preventDefault();
            dropZone.classList.remove('drag');
        });
    });
    dropZone.addEventListener('drop', function (e) {
        var f = e.dataTransfer.files && e.dataTransfer.files[0];
        if (f) setFile(f);
    });

    /* ---------- 上传 ---------- */

    uploadBtn.addEventListener('click', function () {
        if (uploading) return;
        if (!selectedFile) {
            App.setStatus(uploadStatus, '请先选择一个文件', 'err');
            return;
        }
        startUpload(selectedFile);
    });

    function startUpload(file) {
        uploading = true;
        uploadBtn.disabled = true;
        progressWrap.hidden = false;
        bar.style.width = '0%';
        progressText.textContent = '上传中…';
        App.setStatus(uploadStatus, '正在上传…');

        var fd = new FormData();
        fd.append('file', file);

        // 知识管理页会放一个分类下拉；上传页没有这个控件，就不传，后端按"未分类"处理
        var catSel = document.getElementById('categorySel');
        if (catSel && catSel.value) fd.append('categoryId', catSel.value);

        // 用 XHR 才有上传进度，fetch 拿不到
        var xhr = new XMLHttpRequest();
        xhr.open('POST', '/api/kb/upload');

        xhr.upload.onprogress = function (e) {
            if (!e.lengthComputable) return;
            var pct = Math.round(e.loaded / e.total * 100);
            bar.style.width = pct + '%';
            // 上传只占整体耗时的前段，后面是服务端解析 + 逐片向量化
            progressText.textContent = pct < 100 ? '上传 ' + pct + '%' : '解析与向量化…';
        };

        xhr.onload = function () {
            var j = {};
            try { j = JSON.parse(xhr.responseText); } catch (_) {}

            if (xhr.status < 200 || xhr.status >= 300) {
                finish('上传失败：' + (j.message || ('HTTP ' + xhr.status)), 'err');
                return;
            }
            if (!j.taskId) {
                finish(j.message || '已接收，但未返回任务号', 'err');
                return;
            }
            fileInput.value = '';
            setFile(null);
            pollTask(j.taskId);
        };

        xhr.onerror = function () {
            finish('网络错误，上传失败', 'err');
        };

        xhr.send(fd);
    }

    /* ---------- 轮询任务（解析 + 向量化在后台跑，可能要几十秒）---------- */

    function sleep(ms) {
        return new Promise(function (r) { setTimeout(r, ms); });
    }

    async function pollTask(taskId) {
        var startedAt = Date.now();
        for (var i = 0; i < 300; i++) {
            await sleep(1000);
            var j;
            try {
                var r = await fetch('/api/kb/tasks/' + taskId);
                j = await r.json();
            } catch (_) {
                continue;
            }

            var sec = Math.round((Date.now() - startedAt) / 1000);
            progressText.textContent = '解析与向量化… ' + sec + 's';
            bar.style.width = '100%';

            if (j.status === 'SUCCESS') {
                finish('入库成功：' + j.fileName + ' 切分 ' + j.chunks + ' 片，库中共 ' + j.totalChunks + ' 片', 'ok');
                return;
            }
            if (j.status === 'SKIPPED') {
                finish('内容未变，已跳过重建（共 ' + j.totalChunks + ' 片）', 'ok');
                return;
            }
            if (j.status === 'FAILED') {
                finish('入库失败：' + j.message, 'err');
                return;
            }
            if (j.status === 'NOT_FOUND') {
                finish('任务已丢失，请刷新索引查看结果', 'err');
                return;
            }
        }
        finish('处理时间过长，请稍后刷新索引确认结果', 'err');
    }

    function finish(text, cls) {
        uploading = false;
        uploadBtn.disabled = false;
        progressWrap.hidden = true;
        App.setStatus(uploadStatus, text, cls);
        refreshStats();
    }

    /* ---------- 索引展示 + 移除 ---------- */

    docs.addEventListener('click', async function (e) {
        var btn = e.target.closest('.doc-del');
        if (!btn || uploading) return;

        var name = btn.getAttribute('data-name');
        if (!confirm('从索引中移除《' + name + '》？\n原文件会保留在 docs 目录，需要时可重新上传。')) return;

        btn.disabled = true;
        try {
            var r = await fetch('/api/kb/documents/' + encodeURIComponent(name), { method: 'DELETE' });
            var j = await r.json();
            if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
            App.setStatus(uploadStatus, '已移除：' + name + '（' + j.removedChunks + ' 片），剩余 ' + j.totalChunks + ' 片', 'ok');
        } catch (err) {
            App.setStatus(uploadStatus, '移除失败：' + err.message, 'err');
        }
        refreshStats();
    });

    async function refreshStats() {
        var s = await App.fetchStats();
        if (!s) {
            docCount.textContent = '索引不可用';
            return;
        }

        // 页面可以接管表格渲染：知识管理页要加"分类"列和分类筛选，
        // 上传页保持三列原样。用钩子而不是复制一份上传逻辑。
        if (typeof window.renderDocList === 'function') {
            await window.renderDocList(s);
            return;
        }

        var count = App.renderDocTable(docs, s.documents, { delete: true });
        docCount.textContent = count + ' 个文档';
        totalText.textContent = '索引 ' + (s.totalChunks || 0) + ' 片';

        if (count === 0 && !uploadStatus.textContent) {
            App.setStatus(uploadStatus, '还没有文档，先上传一份试试');
        }
    }

    refreshStats();
});
