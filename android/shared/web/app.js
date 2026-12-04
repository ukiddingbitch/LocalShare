'use strict';
const $ = id => document.getElementById(id);
let csrf = '', feed, retryTimer, refreshTimer, toastTimer, filter = 'all', snapshot = { items: [], transfers: [] }, pending = false, refreshAgain = false;
let visiblePages = 1, sessionRevision = 0;
const selected = new Set(), localTransfers = new Map(), uploads = new Set();
function node(tag, className, text) { const el = document.createElement(tag); if (className) el.className = className; if (text !== undefined) el.textContent = text; return el; }
function toast(message) { $('toast').textContent = message; $('toast').hidden = false; clearTimeout(toastTimer); toastTimer = setTimeout(() => { $('toast').hidden = true; }, 5000); }
function status(text, online) { $('status-label').textContent = text; $('status').classList.toggle('online', online); }
function bytes(n) { if (n < 0) return 'unknown'; const units = ['B', 'KB', 'MB', 'GB']; let i = 0; while (n >= 1024 && i < 3) { n /= 1024; i++; } return `${i ? n.toFixed(1) : n} ${units[i]}`; }
function uuid() { if (globalThis.crypto?.randomUUID) return crypto.randomUUID(); const a = new Uint8Array(16); crypto.getRandomValues(a); a[6] = a[6] & 15 | 64; a[8] = a[8] & 63 | 128; const s = Array.from(a, b => b.toString(16).padStart(2, '0')).join(''); return `${s.slice(0,8)}-${s.slice(8,12)}-${s.slice(12,16)}-${s.slice(16,20)}-${s.slice(20)}`; }
function showPairing() { sessionRevision++; visiblePages = 1; selected.clear(); csrf = ''; feed?.close(); clearTimeout(retryTimer); clearTimeout(refreshTimer); $('pair-panel').hidden = false; $('workspace').hidden = true; $('disconnect').hidden = true; $('client-count').hidden = true; $('client-count').textContent = ''; status('Not paired', false); }
async function api(path, options = {}) {
  const headers = { 'X-LocalShare': '1', ...(options.method && options.method !== 'GET' ? { 'X-CSRF-Token': csrf } : {}), ...options.headers };
  const response = await fetch(path, { ...options, headers, credentials: 'same-origin', cache: 'no-store' });
  const result = await response.json();
  if (!response.ok) { if (response.status === 401 && path !== '/api/pair') showPairing(); throw new Error(result.error || `Request failed (${response.status})`); }
  return result;
}
async function refresh() {
  if (pending) { refreshAgain = true; return; }
  pending = true;
  const revision = sessionRevision;
  try {
    const data = await api('/api/state');
    for(let page=1; page<visiblePages && data.hasMore; page++){const next=await api(`/api/state?page=${page}`);data.items.push(...next.items);data.hasMore=next.hasMore;}
    if (revision !== sessionRevision) return;
    csrf = data.csrf; snapshot = data;
    $('clear-all').hidden = data.role !== 'host';
    $('load-more').hidden = !data.hasMore;
    $('storage-info').textContent = data.storage ? `${bytes(data.storage.availableBytes)} available` : '';
    $('pair-panel').hidden = true; $('workspace').hidden = false; $('disconnect').hidden = false; $('client-count').hidden = false;
    $('client-count').textContent = `${data.clients} paired ${data.clients === 1 ? 'device' : 'devices'}`;
    status('Connected to host', true); renderHistory(); renderTransfers();
  } catch (error) { if (csrf) { status('Reconnecting…', false); clearTimeout(retryTimer); retryTimer = setTimeout(reconnect, 3000); } }
  finally { pending = false; if (refreshAgain) { refreshAgain = false; scheduleRefresh(); } }
}
function scheduleRefresh() { clearTimeout(refreshTimer); refreshTimer = setTimeout(refresh, 200); }
function connectFeed() {
  feed?.close(); feed = new EventSource('/api/events');
  feed.onmessage = scheduleRefresh;
  feed.onopen = () => { status('Connected to host', true); refresh(); };
  feed.onerror = () => { status('Reconnecting…', false); clearTimeout(retryTimer); retryTimer = setTimeout(reconnect, 3000); };
}
async function reconnect() { await refresh(); if (csrf) connectFeed(); }
$('pair-form').addEventListener('submit', async e => { e.preventDefault(); const button = e.submitter || $('pair-form').querySelector('button[type="submit"]'); button.disabled = true;
  try { const result = await api('/api/pair', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ code: $('code').value.trim(), name: $('device-name').value }) }); csrf = result.csrf; $('code').value = ''; await refresh(); connectFeed(); }
  catch (error) { toast(error.message); } finally { button.disabled = false; }
});
$('disconnect').onclick = async () => { sessionRevision++; feed?.close(); clearTimeout(retryTimer); clearTimeout(refreshTimer); try { await api('/api/logout', { method: 'POST' }); uploads.forEach(xhr => xhr.abort()); showPairing(); } catch (e) { toast(e.message); } };
$('message').oninput = () => { $('text-count').textContent = $('message').value.length ? `${$('message').value.length.toLocaleString()} characters` : ''; };
$('send-text').onclick = async () => {
  const value = $('message').value; if (!value.trim()) return;
  $('send-text').disabled = true;
  try { await api('/api/text', { method: 'POST', headers: { 'Content-Type': 'text/plain; charset=utf-8' }, body: value }); if ($('message').value === value) $('message').value = ''; $('message').oninput(); toast('Text shared'); await refresh(); }
  catch (e) { toast(e.message); } finally { $('send-text').disabled = false; }
};
function upload(file) {
  return new Promise(resolve => {
    const id = uuid(), xhr = new XMLHttpRequest(), started = Date.now(); let complete = false;
    const t = { id, name: file.name || 'Pasted image.png', total: file.size, done: 0, speed: 0, state: 'transferring', direction: 'upload', cancel: () => { xhr.abort(); api(`/api/cancel/${id}`, { method: 'POST' }).catch(() => {}); } };
    localTransfers.set(id, t); uploads.add(xhr); renderTransfers();
    xhr.open('PUT', `/api/upload?name=${encodeURIComponent(t.name)}`); xhr.setRequestHeader('Content-Type', file.type || 'application/octet-stream'); xhr.setRequestHeader('X-CSRF-Token', csrf); xhr.setRequestHeader('X-Transfer-Id', id);
    xhr.upload.onprogress = e => { t.done = e.loaded; t.speed = e.loaded * 1000 / Math.max(1, Date.now() - started); renderTransfers(); };
    const finish = (state, error) => { if (complete) return; complete = true; t.state = state; uploads.delete(xhr); renderTransfers(); if (error) toast(error); setTimeout(() => { localTransfers.delete(id); renderTransfers(); }, 6000); refresh(); resolve(); };
    xhr.onload = () => { if (xhr.status >= 200 && xhr.status < 300) finish('complete'); else { let message = 'Upload failed. Please retry.'; try { message = JSON.parse(xhr.responseText).error || message; } catch {} if (xhr.status === 401) showPairing(); finish('failed', message); } };
    xhr.onerror = () => finish('failed', 'Connection interrupted. The partial file was discarded. Reconnect and retry.');
    xhr.onabort = () => finish('cancelled'); xhr.timeout = 0; xhr.send(file);
  });
}
let uploadQueue = Promise.resolve();
function enqueue(files) { if (!csrf) { toast('Pair with the host first'); return; } const list = Array.from(files).slice(0,100); uploadQueue = uploadQueue.then(async () => { for (const file of list) { if (!csrf) break; try { await upload(file); } catch (e) { toast(e.message); } } }); }
$('file-input').onchange = e => { enqueue(e.target.files); e.target.value = ''; };
const drop = $('drop-zone');
document.addEventListener('dragover', e => { if (csrf && e.dataTransfer.types.includes('Files')) { e.preventDefault(); drop.classList.add('dragover'); } });
document.addEventListener('dragleave', e => { if (!e.relatedTarget) drop.classList.remove('dragover'); });
document.addEventListener('drop', e => { drop.classList.remove('dragover'); if (e.dataTransfer.files.length) { e.preventDefault(); enqueue(e.dataTransfer.files); } });
document.addEventListener('paste', e => {
  if (!csrf || $('copy-dialog').open) return;
  const files = Array.from(e.clipboardData?.items || []).filter(item => item.kind === 'file').map(item => item.getAsFile()).filter(Boolean);
  if (files.length) { e.preventDefault(); enqueue(files); }
  else if (!['TEXTAREA','INPUT'].includes(document.activeElement.tagName)) { const value = e.clipboardData?.getData('text/plain'); if (value) { e.preventDefault(); $('message').value += value; $('message').oninput(); $('message').focus(); } }
});
async function copyText(text) {
  try { if (window.isSecureContext && navigator.clipboard?.writeText) { await navigator.clipboard.writeText(text); toast('Copied to clipboard'); return; } } catch {}
  const field = node('textarea', 'sr-only'); field.value = text; document.body.append(field); field.focus(); field.select();
  let success = false; try { success = document.execCommand('copy'); } catch {} field.remove();
  if (success) toast('Copied to clipboard'); else { $('copy-fallback').value = text; $('copy-dialog').showModal(); $('copy-fallback').focus(); $('copy-fallback').select(); }
}
$('copy-close').onclick = () => $('copy-dialog').close();
async function copyImage(item) {
  if (!window.isSecureContext || !navigator.clipboard?.write || !globalThis.ClipboardItem) { toast('Image copy needs a secure browser context. Download the image or use its right-click Copy image menu.'); return; }
  try {
    // Promise-backed ClipboardItem preserves the user gesture while the image is fetched.
    const png = fetch(`/api/file/${item.id}?preview=1`).then(r => { if (!r.ok) throw Error(); return r.blob(); }).then(blob => new Promise((resolve, reject) => {
      const image = new Image(), url = URL.createObjectURL(blob);
      image.onload = () => { const canvas = document.createElement('canvas'); canvas.width = image.naturalWidth; canvas.height = image.naturalHeight; canvas.getContext('2d').drawImage(image, 0, 0); URL.revokeObjectURL(url); canvas.toBlob(b => b ? resolve(b) : reject(Error()), 'image/png'); };
      image.onerror = () => { URL.revokeObjectURL(url); reject(Error()); }; image.src = url;
    }));
    await navigator.clipboard.write([new ClipboardItem({ 'image/png': png })]); toast('Image copied');
  } catch { toast('This browser blocked image copy. Download the image or use its right-click menu.'); }
}
function button(text, fn, className = 'text-button') { const b = node('button', className, text); b.type = 'button'; b.onclick = fn; return b; }
function renderHistory() {
  const all = snapshot.items;
  const ids = new Set(all.map(i => i.id)); for (const id of selected) if (!ids.has(id)) selected.delete(id);
  $('history-count').textContent = snapshot.totalItems ?? all.length;
  $('download-selected').disabled = selected.size === 0;
  $('download-selected').textContent = selected.size ? `Download selected (${selected.size})` : 'Download selected';
  const visible = all.filter(i => filter === 'all' || (filter === 'text' ? i.text !== null : filter === 'image' ? i.mime.startsWith('image/') : i.text === null && !i.mime.startsWith('image/')));
  $('empty').hidden = visible.length > 0; $('clear-all').disabled = !all.length;
  const signature = JSON.stringify([filter, all.map(i => [i.id,i.canDelete])]);
  if ($('history').dataset.signature === signature) return;
  const fragment = document.createDocumentFragment();
  for (const item of visible) {
    const card = node('article','item'), head = node('div','item-header');
    head.append(node('span','type-icon', item.text !== null ? '≡' : item.mime.startsWith('image/') ? '▧' : '⇩'));
    const heading = node('div','item-heading'); heading.append(node('h3','',item.text !== null ? 'Text & links' : item.name));
    heading.append(node('p','item-meta',`${item.source} · ${bytes(item.size)} · ${new Date(item.created).toLocaleString(undefined, { month:'short', day:'numeric', hour:'2-digit', minute:'2-digit' })}`)); head.append(heading);
    if (item.text === null) { const check = node('input','select-item'); check.type = 'checkbox'; check.checked = selected.has(item.id); check.setAttribute('aria-label',`Select ${item.name}`); check.onchange = () => { if (check.checked) selected.add(item.id); else selected.delete(item.id); $('download-selected').disabled = !selected.size; $('download-selected').textContent = selected.size ? `Download selected (${selected.size})` : 'Download selected'; }; head.append(check); }
    card.append(head);
    if (item.text !== null) {
      card.append(node('div','text-content',item.text));
      if(item.textTruncated) card.append(button('View text',async()=>{try{const r=await fetch(`/api/text/${item.id}`,{credentials:'same-origin'});if(!r.ok)throw Error('Text unavailable');$('copy-fallback').value=await r.text();$('copy-dialog').showModal();}catch(e){toast(e.message);}}));
    }
    else if (item.size <= 32 * 1024 * 1024 && ['image/png','image/jpeg','image/webp','image/gif'].includes(item.mime)) { const image = node('img','preview'); image.src = `/api/thumbnail/${item.id}`; image.alt = item.name; image.loading = 'lazy'; image.onerror = () => image.remove(); card.append(image); }
    const actions = node('div','item-actions');
    if (item.text !== null) actions.append(button('Copy text', async () => {if(!item.textTruncated)return copyText(item.text);try{const r=await fetch(`/api/text/${item.id}`,{credentials:'same-origin'});if(!r.ok)throw Error('Text unavailable');await copyText(await r.text());}catch(e){toast(e.message);}}));
    else { const link = node('a','secondary compact','Download ↓'); link.href = `/api/file/${item.id}`; link.download = item.name; actions.append(link); if (item.mime.startsWith('image/')) actions.append(button('Copy image', () => copyImage(item))); }
    if(item.canDelete) actions.append(button('Delete', async () => { try { await api(`/api/items/${item.id}`, { method:'DELETE' }); await refresh(); } catch(e) { toast(e.message); } },'text-button danger'));
    card.append(actions); fragment.append(card);
  }
  // Keep the focused control stable during progress-only updates.
  $('history').replaceChildren(fragment); $('history').dataset.signature = signature;
}
function renderTransfers() {
  const merged = new Map(snapshot.transfers.filter(t => t.state === 'transferring').map(t => [t.id,t]));
  for (const [id,t] of localTransfers) merged.set(id,t);
  const fragment = document.createDocumentFragment();
  for (const t of merged.values()) {
    const row = node('div','transfer'), info = node('div'); info.append(node('strong','',t.name));
    info.append(node('small','',`${t.state} · ${bytes(t.done)} / ${bytes(t.total)} · ${bytes(t.speed || 0)}/s${t.speed>0&&t.total>t.done ? ` · ${Math.ceil((t.total-t.done)/t.speed)}s left` : ''}`)); row.append(info);
    if (t.state === 'transferring' && (t.cancel || t.canCancel)) row.append(button('Cancel', () => { if (t.cancel) t.cancel(); else api(`/api/cancel/${t.id}`, { method:'POST' }).catch(e => toast(e.message)); }));
    const progress = node('progress'); if (t.total > 0) { progress.max = t.total; progress.value = t.done; } progress.setAttribute('aria-label',`Transfer progress for ${t.name}`); row.append(progress); fragment.append(row);
  }
  $('transfers').replaceChildren(fragment);
}
document.querySelectorAll('[data-filter]').forEach(b => b.onclick = () => { filter = b.dataset.filter; document.querySelectorAll('[data-filter]').forEach(f => { f.classList.toggle('active', f === b); f.setAttribute('aria-pressed',String(f === b)); }); renderHistory(); });
$('download-selected').onclick = () => { if (selected.size > 100) { toast('Select at most 100 files per archive'); return; } const a = node('a'); a.href = `/api/archive?ids=${Array.from(selected).join(',')}`; a.download = 'LocalShare.zip'; document.body.append(a); a.click(); a.remove(); };
$('load-more').onclick = async () => {visiblePages++;await refresh();};
$('clear-all').onclick = () => $('confirm-dialog').showModal(); $('confirm-no').onclick = () => $('confirm-dialog').close();
$('confirm-yes').onclick = async () => { $('confirm-dialog').close(); try { await api('/api/items', { method:'DELETE' }); await refresh(); } catch(e) { toast(e.message); } };
document.addEventListener('visibilitychange', () => { if (!document.hidden && csrf) reconnect(); });
async function init() {
  const token = location.hash.slice(1); if (token) { history.replaceState(null,'',location.pathname); $('code').value = token; $('pair-form').requestSubmit(); }
  else { await refresh(); if (csrf) connectFeed(); }
}
init();
