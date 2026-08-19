/* 质检规范 LLM Wiki 前端交互脚本 */

// 工具：JSON 请求
async function postJSON(url, body) {
  const resp = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  if (!resp.ok) {
    const text = await resp.text();
    throw new Error(`HTTP ${resp.status}: ${text}`);
  }
  return resp.json();
}

async function getJSON(url) {
  const resp = await fetch(url);
  if (!resp.ok) {
    const text = await resp.text();
    throw new Error(`HTTP ${resp.status}: ${text}`);
  }
  return resp.json();
}

// 渲染来源列表（双重溯源：Wiki 页 + 原 PDF）
function renderSources(sources) {
  if (!sources || sources.length === 0) {
    return '<div class="muted">（无来源）</div>';
  }
  return '<h4>来源追踪</h4><ul class="source-list">' + sources.map(s => {
    const score = s.score != null ? `score=${s.score}` : '';
    const wiki = s.pageId ? `<span class="tag tag-wiki">Wiki: ${escapeHtml(s.title || s.pageId)}</span>` : '';
    const pdf = s.fileName ? `<span class="tag tag-pdf">PDF: ${escapeHtml(s.fileName)}</span>` : '';
    const part = s.partNumber != null ? `<span class="tag">第${s.partNumber}部分</span>` : '';
    return `<li><span class="src-pos">#${s.position}</span> ${wiki} ${pdf} ${part} <span class="tag tag-score">${score}</span><div class="src-preview">${escapeHtml(s.preview || '')}</div></li>`;
  }).join('') + '</ul>';
}

// 渲染质检方案
function renderScheme(scheme) {
  if (scheme.status === 'rejected') {
    return `<div class="alert alert-warn"><b>未识别到质检方案要求</b><br>${escapeHtml(scheme.message)}<br><span class="muted">${escapeHtml(scheme.suggestion || '')}</span></div>`;
  }
  if (!scheme.checkItem || scheme.checkItem.length === 0) {
    return `<div class="alert alert-warn">方案生成完成，但未匹配到合法检查项。</div>`;
  }
  let html = `<div class="scheme-card"><h4>${escapeHtml(scheme.schemeName || '未命名方案')}</h4>`;
  html += `<p class="muted">${escapeHtml(scheme.description || '')}</p>`;
  html += '<table class="scheme-table"><thead><tr><th>checkCode</th><th>检查项</th><th>参数</th></tr></thead><tbody>';
  scheme.checkItem.forEach(item => {
    const params = item.params ? Object.entries(item.params).map(([k, v]) => `${k}=${JSON.stringify(v)}`).join('<br>') : '';
    html += `<tr><td><code>${escapeHtml(item.checkCode)}</code></td><td>${escapeHtml(item.checkName || '')}</td><td class="params-cell">${params}</td></tr>`;
  });
  html += '</tbody></table></div>';
  return html;
}

// 渲染 Wiki 页面列表
function renderWikiPages(pages) {
  if (!pages || pages.length === 0) {
    return '<div class="muted">（暂无 Wiki 页面，请先摄取）</div>';
  }
  return '<table class="wiki-table"><thead><tr><th>标题</th><th>分类</th><th>部分</th><th>摘要</th><th>操作</th></tr></thead><tbody>' +
    pages.map(p => `<tr>
      <td>${escapeHtml(p.title)}</td>
      <td><span class="tag">${escapeHtml(p.category)}</span></td>
      <td>${p.partNumber != null ? '第' + p.partNumber + '部分' : '-'}</td>
      <td class="muted">${escapeHtml(p.summary || '')}</td>
      <td><button class="btn btn-ghost btn-sm" onclick="viewWikiPage('${escapeHtml(p.id)}')">查看</button></td>
    </tr>`).join('') + '</tbody></table>';
}

async function viewWikiPage(pageId) {
  try {
    const detail = await getJSON('/api/wiki/pages/' + encodeURIComponent(pageId));
    const html = `<h4>${escapeHtml(detail.info.title)}</h4>
      <div class="muted">分类: ${escapeHtml(detail.info.category)} | 部分编号: ${detail.info.partNumber != null ? detail.info.partNumber : '-'} | 路径: ${escapeHtml(detail.info.path)}</div>
      <pre class="wiki-content">${escapeHtml(detail.content)}</pre>`;
    document.getElementById('wk-detail-result').innerHTML = html;
  } catch (e) {
    document.getElementById('wk-detail-result').innerHTML = `<div class="alert alert-error">${escapeHtml(e.message)}</div>`;
  }
}

function escapeHtml(text) {
  if (text == null) return '';
  const div = document.createElement('div');
  div.textContent = String(text);
  return div.innerHTML;
}

function setLoading(el, text) {
  el.innerHTML = `<div class="loading">${escapeHtml(text || '处理中...')}</div>`;
}

function showError(el, err) {
  el.innerHTML = `<div class="alert alert-error">${escapeHtml(err.message)}</div>`;
}

// 标签切换
document.querySelectorAll('.nav-item').forEach(item => {
  item.addEventListener('click', () => {
    document.querySelectorAll('.nav-item').forEach(n => n.classList.remove('active'));
    document.querySelectorAll('.tab-panel').forEach(p => p.classList.remove('active'));
    item.classList.add('active');
    document.getElementById('tab-' + item.dataset.tab).classList.add('active');
  });
});

// 刷新状态
async function refreshStatus() {
  try {
    const h = await getJSON('/api/health');
    document.getElementById('kb-badge').textContent = '知识库: ' + (h.knowledgeBaseId || '-');
    document.getElementById('wiki-status').textContent = 'Wiki: ' + (h.wikiReady ? `${h.wikiPageCount} 页就绪` : '未就绪');
    document.getElementById('wiki-status').className = h.wikiReady ? 'badge-ok' : 'muted';
  } catch (e) {
    document.getElementById('wiki-status').textContent = '状态获取失败';
  }
}

document.getElementById('btn-refresh').addEventListener('click', refreshStatus);

// 摄取 / 重建
// 后端 /api/wiki/ingest 为 POST 方法（变更性操作），rebuild 通过 query 参数传递
async function doIngest(rebuild) {
  const resultEl = document.querySelector('#tab-quickstart .result-block') || document.getElementById('qs-result');
  setLoading(resultEl, rebuild ? '重建中（编译 PDF → Wiki → 索引）...' : '摄取中...');
  try {
    const resp = await fetch('/api/wiki/ingest?rebuild=' + rebuild, { method: 'POST' });
    if (!resp.ok) {
      const text = await resp.text();
      throw new Error(`HTTP ${resp.status}: ${text}`);
    }
    const result = await resp.json();
    resultEl.innerHTML = `<div class="alert alert-ok"><b>${rebuild ? '重建' : '摄取'}完成</b><br>
      状态: ${escapeHtml(result.status)} | 跳过: ${result.skipped}<br>
      PDF: ${result.sourceCount} | Wiki 页: ${result.wikiPageCount} | 索引 chunk: ${result.indexedDocumentCount}<br>
      <span class="muted">${escapeHtml(result.message || '')}</span></div>`;
    refreshStatus();
  } catch (e) {
    showError(resultEl, e);
  }
}

document.getElementById('btn-ingest').addEventListener('click', () => doIngest(false));
document.getElementById('btn-rebuild').addEventListener('click', () => {
  if (confirm('重建将清空并重新编译 Wiki、重建向量索引，确认继续？')) doIngest(true);
});

// RAG 问答
document.getElementById('qs-run').addEventListener('click', async () => {
  const el = document.getElementById('qs-result');
  const q = document.getElementById('qs-question').value.trim();
  const topK = parseInt(document.getElementById('qs-topk').value) || 3;
  if (!q) { el.innerHTML = '<div class="alert alert-warn">请输入问题</div>'; return; }
  setLoading(el);
  try {
    const r = await postJSON('/api/quickstart', { question: q, top_k: topK });
    el.innerHTML = `<div class="answer">${escapeHtml(r.answer)}</div>` + renderSources(r.sources);
  } catch (e) { showError(el, e); }
});

// 向量检索
document.getElementById('rt-run').addEventListener('click', async () => {
  const el = document.getElementById('rt-result');
  const q = document.getElementById('rt-question').value.trim();
  const topK = parseInt(document.getElementById('rt-topk').value) || 3;
  const fileName = document.getElementById('rt-filename').value.trim();
  if (!q) { el.innerHTML = '<div class="alert alert-warn">请输入问题</div>'; return; }
  setLoading(el);
  try {
    const r = await postJSON('/api/retrieve', { question: q, top_k: topK, file_name: fileName || null });
    el.innerHTML = renderSources(r.sources);
  } catch (e) { showError(el, e); }
});

// 按部分检索
document.getElementById('rp-run').addEventListener('click', async () => {
  const el = document.getElementById('rp-result');
  const q = document.getElementById('rp-question').value.trim();
  const part = parseInt(document.getElementById('rp-part').value) || 1;
  const topK = parseInt(document.getElementById('rp-topk').value) || 3;
  if (!q) { el.innerHTML = '<div class="alert alert-warn">请输入问题</div>'; return; }
  setLoading(el);
  try {
    const r = await postJSON('/api/retrieve/part', { question: q, part_number: part, top_k: topK });
    el.innerHTML = renderSources(r.sources);
  } catch (e) { showError(el, e); }
});

// 全文总结
document.getElementById('sm-run').addEventListener('click', async () => {
  const el = document.getElementById('sm-result');
  const q = document.getElementById('sm-question').value.trim();
  setLoading(el, '总结中（遍历全部 Wiki 页面）...');
  try {
    const r = await postJSON('/api/summary', { question: q });
    el.innerHTML = `<div class="answer">${escapeHtml(r.answer)}</div>`;
  } catch (e) { showError(el, e); }
});

// 流式回答
let currentEventSource = null;
document.getElementById('st-run').addEventListener('click', () => {
  const el = document.getElementById('st-result');
  const q = document.getElementById('st-question').value.trim();
  const topK = parseInt(document.getElementById('st-topk').value) || 3;
  if (!q) { el.innerHTML = '<div class="alert alert-warn">请输入问题</div>'; return; }
  el.innerHTML = '<div class="answer" id="st-answer"></div><div id="st-sources"></div>';
  const answerEl = document.getElementById('st-answer');
  answerEl.textContent = '';

  // 用 fetch + ReadableStream 处理 SSE
  fetch('/api/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' },
    body: JSON.stringify({ question: q, top_k: topK }),
  }).then(resp => {
    const reader = resp.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    const pump = () => reader.read().then(({ done, value }) => {
      if (done) return;
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split('\n');
      buffer = lines.pop();
      for (const line of lines) {
        if (line.startsWith('data:')) {
          const data = line.slice(5).trim();
          if (data.startsWith('{')) {
            try {
              const obj = JSON.parse(data);
              if (obj.token) answerEl.textContent += obj.token;
              if (obj.sources) {
                document.getElementById('st-sources').innerHTML = renderSources(obj.sources);
              }
            } catch (e) {}
          }
        }
      }
      pump();
    });
    pump();
  }).catch(e => showError(el, e));
});

document.getElementById('st-stop').addEventListener('click', () => {
  if (currentEventSource) { currentEventSource.close(); currentEventSource = null; }
});

// 方案编排
document.getElementById('sc-run').addEventListener('click', async () => {
  const el = document.getElementById('sc-result');
  const req = document.getElementById('sc-requirement').value.trim();
  const topK = parseInt(document.getElementById('sc-topk').value) || 5;
  if (!req) { el.innerHTML = '<div class="alert alert-warn">请输入需求</div>'; return; }
  setLoading(el, '意图识别 + 方案生成中...');
  try {
    const r = await postJSON('/api/scheme/generate', { requirement: req, context_top_k: topK });
    el.innerHTML = renderScheme(r);
  } catch (e) { showError(el, e); }
});

document.getElementById('sc-items').addEventListener('click', async () => {
  const el = document.getElementById('sc-items-result');
  el.style.display = 'block';
  setLoading(el, '加载检查项清单...');
  try {
    const r = await getJSON('/api/scheme/check-items');
    const items = r.data || [];
    el.innerHTML = `<h4>预定义检查项（${items.length} 项）</h4><table class="scheme-table"><thead><tr><th>checkCode</th><th>名称</th><th>说明</th><th>参数</th></tr></thead><tbody>` +
      items.map(i => `<tr><td><code>${escapeHtml(i.checkCode)}</code></td><td>${escapeHtml(i.checkName)}</td><td class="muted">${escapeHtml(i.checkDesc)}</td><td class="params-cell">${escapeHtml((i.paramNames || []).join(', '))}</td></tr>`).join('') +
      '</tbody></table>';
  } catch (e) { showError(el, e); }
});

// Wiki 浏览
document.getElementById('wk-list').addEventListener('click', async () => {
  const el = document.getElementById('wk-list-result');
  setLoading(el, '加载 Wiki 页面...');
  try {
    const pages = await getJSON('/api/wiki/pages');
    document.getElementById('wk-count').textContent = `共 ${pages.length} 个页面`;
    el.innerHTML = renderWikiPages(pages);
  } catch (e) { showError(el, e); }
});

// 初始化
refreshStatus();
