/* Host dashboard. Invitations and credentials are never persisted by this script. */
'use strict';
document.documentElement.dataset.hostDashboard = 'true';
const hostEl = id => document.getElementById(id);
const lanHostPortal = /^\/manage\/?$/.test(location.pathname);
const hostLockMessage = lanHostPortal
  ? 'Open the full owner link printed when the server started once. This browser will then be remembered automatically. If its cookies were deleted or you are using a different browser or server IP, use a fresh startup link.'
  : 'Press Enter in the server terminal to reopen this dashboard.';
let hostCsrf = '', hostState = {}, hostBusy = false, hostLocked = false, qrIdentity = '';
async function hostRequest(path, method = 'GET', body) {
  const headers = { 'X-LocalShare': '1' };
  if (method !== 'GET' && path !== '/api/bootstrap') headers['X-CSRF-Token'] = hostCsrf;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), credentials:'same-origin', cache:'no-store' });
  let data; try { data = await response.json(); } catch { data = {}; }
  if (!response.ok) { if (response.status === 401 && path !== '/api/bootstrap') lockHost(); throw Error(data.error || `Request failed (${response.status})`); }
  return data;
}
function hostError(error) { hostEl('host-error').textContent = error.message || 'Could not complete the action.'; hostEl('host-error').hidden = false; }
function lockHost(message = hostLockMessage) {
  if (typeof showPairing === 'function') showPairing();
  hostState = {}; qrIdentity = ''; hostEl('host-pin').textContent = ''; hostEl('host-url').value = ''; hostEl('host-qr').removeAttribute('src'); hostEl('host-client-list').replaceChildren();
  hostLocked = true; hostCsrf = ''; hostEl('host-panel').hidden = true; hostEl('workspace').hidden = true;
  hostEl('host-login').hidden = false; hostEl('host-login').querySelector('h2').textContent = 'Host dashboard locked'; hostEl('host-login-message').textContent = message;
  hostEl('disconnect').hidden = true; hostEl('client-count').hidden = true;
}
async function refreshHost() {
  if (hostLocked || hostBusy) return;
  hostBusy = true;
  try {
    const data = await hostRequest('/api/host/state'); if (hostLocked) return; hostState = data;
    hostEl('host-reference-form').closest('.host-original').hidden = Boolean(data.lanAdmin) || data.canReference === false;
    const addresses = data.addresses || [], select = hostEl('host-address'), previous = select.value;
    if (JSON.stringify(addresses) !== select.dataset.addresses && document.activeElement !== select) {
      select.replaceChildren(...addresses.map(entry => { const option = document.createElement('option'); option.value = entry.address; option.textContent = `${entry.name || entry.interfaceName || 'Local network'} · ${entry.address}`; return option; }));
      select.dataset.addresses = JSON.stringify(addresses);
      select.value = addresses.some(a=>a.address===previous) ? previous : data.selectedAddress || addresses[0]?.address || '';
    }
    const active = Boolean(data.running || data.requested);
    hostEl('host-toggle').textContent = active ? 'Stop sharing' : 'Start sharing'; hostEl('host-toggle').disabled = !active && !addresses.length;
    select.disabled = active || Boolean(data.lanAdmin); hostEl('host-status').textContent = data.running ? 'Sharing on local network' : data.requested ? 'Waiting for network' : addresses.length ? 'Server stopped' : 'Connect to Wi-Fi or Ethernet';
    hostEl('host-connection').hidden = !data.running; hostEl('host-url').value = data.url || '';
    hostEl('host-invitation').hidden = !data.running;
    const remaining = Math.max(0, Math.ceil(((data.expires || 0) - Date.now()) / 1000));
    hostEl('host-pin').textContent = remaining && data.running ? data.pin || '' : 'Expired';
    hostEl('host-expiry').textContent = remaining ? `${Math.floor(remaining/60)}:${String(remaining%60).padStart(2,'0')} left` : 'Use New code';
    hostEl('host-qr').hidden = !remaining || !data.running;
    const identity = `${data.expires}:${(data.clients || []).map(c=>c.id).join(',')}`;
    if (identity !== qrIdentity && data.running && remaining) { qrIdentity = identity; hostEl('host-qr').src = `/api/host/qr?v=${Date.now()}`; }
    if (!data.running) qrIdentity = '';
    const fragment = document.createDocumentFragment();
    for (const client of data.clients || []) {
      const row = document.createElement('li'); row.className='host-device';
      const info=document.createElement('div'); info.className='host-device-info';
      const name=document.createElement('strong'); name.textContent=client.name; const address=document.createElement('small'); address.textContent=client.address || '';
      info.append(name,address); const button=document.createElement('button'); button.className='secondary compact';button.type='button';button.textContent='Disconnect';
      button.onclick=()=>hostAction(`/api/host/clients/${encodeURIComponent(client.id)}`,'DELETE');row.append(info,button);fragment.append(row);
    }
    hostEl('host-client-list').replaceChildren(fragment);hostEl('host-devices').hidden=!(data.clients || []).length;
  } catch(error) { if(!hostLocked)hostError(error); } finally { hostBusy=false; }
}
async function hostAction(path, method='POST', body) {
  hostEl('host-error').hidden=true;
  try { await hostRequest(path,method,body); await refreshHost(); if(typeof refresh==='function')await refresh(); }
  catch(error) { if(!hostLocked)hostError(error); }
}
hostEl('host-toggle').onclick=()=>hostState.running || hostState.requested ? hostAction('/api/host/stop') : hostAction('/api/host/start','POST',{address:hostEl('host-address').value});
hostEl('host-renew').onclick=()=>hostAction('/api/host/renew');
hostEl('host-copy-url').onclick=()=>{if(hostState.url && typeof copyText==='function')copyText(hostState.url);};
hostEl('host-reference-form').onsubmit=async event=>{event.preventDefault();const field=hostEl('host-reference');const value=field.value.trim().replace(/^"|"$/g,'');if(!value)return;await hostAction('/api/host/reference','POST',{path:value});if(hostEl('host-error').hidden)field.value='';};
async function openHost() {
  const fragment=location.hash.slice(1), token=fragment.startsWith('bootstrap=') ? fragment.slice('bootstrap='.length) : fragment;history.replaceState(null,'',location.pathname);
  try {
    if(token) { try { hostCsrf=(await hostRequest('/api/bootstrap','POST',{token})).csrf; } catch {} }
    const state=await hostRequest('/api/state');hostCsrf=state.csrf;
    if(state.role!=='host')throw Error('Host authorization is required.');
    const app=document.createElement('script');app.src='/app.js';
    await new Promise((resolve,reject)=>{app.onload=resolve;app.onerror=()=>reject(Error('Could not load the shared interface.'));document.head.append(app);});
    if(lanHostPortal)document.documentElement.dataset.rememberedOwner='true';
    else {hostEl('disconnect').textContent='Lock dashboard';hostEl('disconnect').addEventListener('click',()=>setTimeout(()=>lockHost(),0));}
    hostEl('host-login').hidden=true;hostEl('host-panel').hidden=false;
    await refreshHost();setInterval(refreshHost,2000);
  } catch { lockHost(); }
}
window.addEventListener('hashchange',()=>{if(location.hash)location.reload();});
openHost();
