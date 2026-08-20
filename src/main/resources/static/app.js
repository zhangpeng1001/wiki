/* 质检规范 LLM Wiki 前端交互脚本（纯 LLM Wiki 范式，无 RAG） */

// 工具：POST JSON 请求
async function postJSON(url, body) {
  const resp = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body || {}),
  });
  if (!resp.ok) {
    const text = await resp.text();
    throw new Error(`HTTP ${resp.status}: ${text}`);
  }
  return resp.json();
}

// 工具：POST 无 Body 请求（用于 query 参数端点）
async function postNoBody(url) {
  const resp = await fetch(url, { method: 'POST' });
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

// 工具：构造带 query 参数的 URL。
// 这里统一用 URLSearchParams 处理编码，避免手写字符串拼接时遗漏转义规则。
// 尤其是 pageId 这类业务字段本身可能包含斜杠、空格、中文，若直接拼到路径上，
// 很容易在浏览器、网关或 Spring 路由层被当成多级路径而不是单个参数值。
function buildUrl(path, queryParams) {
  if (!queryParams || Object.keys(queryParams).length === 0) {
    return path;
  }
  const search = new URLSearchParams();
  Object.entries(queryParams).forEach(([key, value]) => {
    if (value == null) {
      return;
    }
    search.set(key, String(value));
  });
  const query = search.toString();
  return query ? `${path}?${query}` : path;
}

// 渲染来源列表（双重溯源：Wiki 页 + 原 PDF）。纯 LLM Wiki 范式下不再有 score 字段。
function renderSources(sources) {
  if (!sources || sources.length === 0) {
    return '<div class="muted">（无来源）</div>';
  }
  return '<h4>来源追踪</h4><ul class="source-list">' + sources.map(s => {
    const wiki = s.pageId ? `<span class="tag tag-wiki">Wiki: ${escapeHtml(s.title || s.pageId)}</span>` : '';
    const pdf = s.fileName ? `<span class="tag tag-pdf">PDF: ${escapeHtml(s.fileName)}</span>` : '';
    const part = s.partNumber != null ? `<span class="tag">第${s.partNumber}部分</span>` : '';
    const page = s.pageNumber != null ? `<span class="tag">第${s.pageNumber}页</span>` : '';
    return `<li><span class="src-pos">#${s.position}</span> ${wiki} ${pdf} ${part} ${page}<div class="src-preview">${escapeHtml(s.preview || '')}</div></li>`;
  }).join('') + '</ul>';
}

// 渲染质检方案
function renderScheme(response) {
  const scheme = normalizeSchemeResponse(response);
  if (scheme.status === 'rejected') {
    return `<div class="alert alert-warn"><b>未识别到质检方案要求</b><br>${escapeHtml(scheme.message)}<br><span class="muted">${escapeHtml(scheme.suggestion || '')}</span></div>`;
  }
  if (!scheme.checkItem || scheme.checkItem.length === 0) {
    return `<div class="alert alert-warn">方案生成完成，但未匹配到合法检查项。</div>`;
  }
  let html = `<div class="scheme-card"><h4>${escapeHtml(scheme.schemeName || '未命名方案')}</h4>`;
  html += `<p class="muted">${escapeHtml(scheme.description || '')}</p>`;
  html += '<table class="scheme-table"><thead><tr><th>checkCode</th><th>检查项</th><th>dataName（图层）</th><th>规则参数</th></tr></thead><tbody>';
  scheme.checkItem.forEach(item => {
    const dataName = resolveSchemeDataName(item);
    html += `<tr><td><code>${escapeHtml(item.checkCode)}</code></td><td>${escapeHtml(item.checkName || '')}</td><td>${escapeHtml(dataName)}</td><td class="params-cell">${renderParams(item.params)}</td></tr>`;
  });
  html += '</tbody></table></div>';
  return html;
}

// 归一化方案接口响应结构。
// 当前后端 `/api/scheme/generate` 直接返回 QualitySchemeResponse：schemeName/description/checkItem。
// 这里仍兼容 data/result/scheme 包裹以及 checkItems/items 别名，是为了前后端联调或旧缓存脚本存在时，
// 页面仍能优先按“当前实际返回值”展示，避免因为外层包裹变化导致 dataName 和检查项列表整块丢失。
function normalizeSchemeResponse(response) {
  const scheme = response && (response.data || response.result || response.scheme || response);
  if (!scheme || typeof scheme !== 'object') {
    return { checkItem: [] };
  }
  const checkItem = Array.isArray(scheme.checkItem)
    ? scheme.checkItem
    : Array.isArray(scheme.checkItems)
      ? scheme.checkItems
      : Array.isArray(scheme.items)
        ? scheme.items
        : [];
  return { ...scheme, checkItem };
}

// 读取方案检查项中的图层字段。
// 新接口把图层名称放在检查项顶层 dataName，与 checkCode/checkName 同级；这是页面展示的主路径。
// data_name 以及 params.dataName/params.data_name 只作为历史响应兼容，避免 LLM 或旧服务仍按旧结构返回时表格为空。
function resolveSchemeDataName(item) {
  if (!item || typeof item !== 'object') {
    return '';
  }
  const topLevelDataName = firstNonBlank(item.dataName, item.data_name);
  if (topLevelDataName) {
    return topLevelDataName;
  }
  const params = item.params && typeof item.params === 'object' ? item.params : {};
  return firstNonBlank(params.dataName, params.data_name);
}

// 返回第一个非空白字段值。
// dataName 理论上是字符串，但这里统一转字符串处理，是为了兼容接口调试阶段把枚举、数字或其它简单值误传过来的情况；
// 页面展示只需要稳定可见，不应因为类型轻微偏差把已有值吞掉。
function firstNonBlank(...values) {
  for (const value of values) {
    if (value == null) {
      continue;
    }
    const text = String(value).trim();
    if (text) {
      return text;
    }
  }
  return '';
}

// 渲染规则参数键值对。
// 参数值来自 LLM 结构化输出，必须逐项转义后再拼接 HTML，避免字段值中出现尖括号时污染页面结构。
function renderParams(params) {
  if (!params || Object.keys(params).length === 0) {
    return '<span class="muted">无</span>';
  }
  return Object.entries(params)
    .map(([k, v]) => `${escapeHtml(k)}=${escapeHtml(JSON.stringify(v))}`)
    .join('<br>');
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
      <td><button class="btn btn-ghost btn-sm wk-view-btn" data-page-id="${encodeURIComponent(p.id)}">查看</button></td>
    </tr>`).join('') + '</tbody></table>';
}

async function viewWikiPage(pageId) {
  try {
    // Wiki pageId 的语义是“相对路径去掉扩展名”，典型值如 sources/part2_检测点。
    // 若把它放到 /pages/{pageId} 这种路径参数位置，中间的 / 会被服务器当成分隔符，
    // 导致前端虽然做了 encodeURIComponent，后端仍可能出现 404 或参数截断。
    // 因此这里统一改为 query 参数形式，由后端按 pageId 原值解析。
    const detail = await getJSON(buildUrl('/api/wiki/pages', { pageId }));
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

// Wiki 页面列表是运行时动态插入的，不能在渲染前直接给按钮逐个绑事件。
// 这里使用事件代理统一处理“查看”按钮点击，既避免内联 onclick，也避免 pageId 中的引号、斜杠把 HTML/JS 字符串打断。
document.getElementById('wk-list-result').addEventListener('click', event => {
  const button = event.target.closest('.wk-view-btn');
  if (!button) {
    return;
  }
  const encodedPageId = button.dataset.pageId;
  if (!encodedPageId) {
    return;
  }
  viewWikiPage(decodeURIComponent(encodedPageId));
});

// 一键摄取
document.getElementById('ig-run').addEventListener('click', async () => {
  const el = document.getElementById('ig-result');
  const rebuild = document.getElementById('ig-rebuild').checked;
  setLoading(el, rebuild ? '一键重建中（解析 PDF → 编译来源页 → 生成主题页 → 生成索引）...' : '一键摄取中...');
  try {
    const r = await postNoBody(buildUrl('/api/wiki/ingest', { rebuild }));
    const stepsHtml = (r.steps || []).map(s => {
      const cls = s.status === 'ok' ? 'alert-ok' : 'alert-error';
      return `<div class="alert ${cls}"><b>Step ${s.step}</b> | ${escapeHtml(s.status)} | count=${s.count} | cacheHits=${s.cacheHits}<br><span class="muted">${escapeHtml(s.message || '')}</span></div>`;
    }).join('');
    const headCls = r.status === 'ok' ? 'alert-ok' : 'alert-error';
    el.innerHTML = `<div class="alert ${headCls}"><b>一键${rebuild ? '重建' : '摄取'}: ${escapeHtml(r.status)}</b><br>
      PDF: ${r.sourceCount} | Wiki 页: ${r.wikiPageCount}<br>
      <span class="muted">${escapeHtml(r.message || '')}</span></div>${stepsHtml}`;
    refreshStatus();
  } catch (e) { showError(el, e); }
});

// 分步执行
async function runStep(step) {
  const stepEl = document.getElementById('step-' + step);
  const statusEl = stepEl.querySelector('.step-status');
  const resultEl = stepEl.querySelector('.step-result');
  let url = '';
  let loadingText = '';
  if (step === 1) {
    const force = document.getElementById('s1-force').checked;
    url = buildUrl('/api/wiki/ingest/parse-pdfs', { forceReparse: force });
    loadingText = '解析 PDF 中（带 SHA-256 缓存）...';
  } else if (step === 2) {
    const rebuild = document.getElementById('s2-rebuild').checked;
    url = buildUrl('/api/wiki/ingest/compile-sources', { rebuild });
    loadingText = 'LLM 编译来源页中...';
  } else if (step === 3) {
    const rebuild = document.getElementById('s3-rebuild').checked;
    url = buildUrl('/api/wiki/ingest/generate-topics', { rebuild });
    loadingText = rebuild ? 'LLM 强制重新生成主题页中...' : 'LLM 生成主题页中（命中指纹则跳过）...';
  } else if (step === 4) {
    url = '/api/wiki/ingest/generate-index';
    loadingText = '生成 INDEX/AGENTS/log 中...';
  }
  statusEl.className = 'step-status badge';
  statusEl.textContent = '执行中';
  setLoading(resultEl, loadingText);
  try {
    const r = await postNoBody(url);
    const ok = r.status === 'ok';
    statusEl.className = 'step-status ' + (ok ? 'badge-ok' : 'badge-fail');
    statusEl.textContent = ok ? '✓ 成功' : '✗ 失败';
    resultEl.innerHTML = `<div class="alert ${ok ? 'alert-ok' : 'alert-error'}">
      <b>${escapeHtml(r.step)}</b> | ${escapeHtml(r.status)} | count=${r.count} | cacheHits=${r.cacheHits}<br>
      <span class="muted">${escapeHtml(r.message || '')}</span></div>`;
    refreshStatus();
  } catch (e) {
    statusEl.className = 'step-status badge-fail';
    statusEl.textContent = '✗ 失败';
    showError(resultEl, e);
  }
}
window.runStep = runStep;

// Wiki 问答
document.getElementById('qs-run').addEventListener('click', async () => {
  const el = document.getElementById('qs-result');
  const q = document.getElementById('qs-question').value.trim();
  if (!q) { el.innerHTML = '<div class="alert alert-warn">请输入问题</div>'; return; }
  setLoading(el, 'LLM 导航式问答中（选页 → 读页 → 答题）...');
  try {
    const r = await postJSON('/api/quickstart', { question: q });
    el.innerHTML = `<div class="answer">${escapeHtml(r.answer)}</div>` + renderSources(r.sources);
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
document.getElementById('st-run').addEventListener('click', () => {
  const el = document.getElementById('st-result');
  const q = document.getElementById('st-question').value.trim();
  if (!q) { el.innerHTML = '<div class="alert alert-warn">请输入问题</div>'; return; }
  el.innerHTML = '<div class="answer" id="st-answer"></div><div id="st-sources"></div>';
  const answerEl = document.getElementById('st-answer');
  answerEl.textContent = '';

  // 用 fetch + ReadableStream 处理 SSE
  fetch('/api/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' },
    body: JSON.stringify({ question: q }),
  }).then(async resp => {
    // 流式接口如果返回 4xx/5xx，浏览器不会自动抛错。
    // 若这里不主动检查 resp.ok，页面上通常只会表现为“没有任何输出”，排查成本很高。
    if (!resp.ok) {
      const text = await resp.text();
      throw new Error(`HTTP ${resp.status}: ${text}`);
    }
    if (!resp.body) {
      throw new Error('流式响应体为空，无法读取 SSE 数据');
    }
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
  // 当前实现无外部 EventSource 可停；按钮保留以便后续扩展。
});

// 方案编排
document.getElementById('sc-run').addEventListener('click', async () => {
  const el = document.getElementById('sc-result');
  const req = document.getElementById('sc-requirement').value.trim();
  if (!req) { el.innerHTML = '<div class="alert alert-warn">请输入需求</div>'; return; }
  setLoading(el, '意图识别 + 方案生成中...');
  try {
    const r = await postJSON('/api/scheme/generate', { requirement: req });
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
