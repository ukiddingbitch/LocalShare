/* Real Chromium/HTTP integration on ephemeral loopback ports, not a physical LAN test. */
'use strict';
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const readline = require('node:readline');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const ROOT = path.resolve(__dirname, '..');
const python = process.env.LOCALSHARE_TEST_PYTHON || (process.platform === 'win32' ? 'python' : 'python3');
const fixture = spawn(python, ['-I', '-S', '-u', path.join(ROOT, 'tools', 'lan_fixture.py')], {stdio:['pipe','pipe','pipe'], windowsHide:true});
const secrets = new Set(), queue = [], waiters = [];
let exited = false;
const ended = new Promise(resolve => fixture.once('close', code => {exited = true; resolve(code);}));
fixture.on('error', () => {for (const waiter of waiters.splice(0)) waiter.reject(Error('LAN browser fixture could not start.'));});
// Diagnostic content can contain private fixture values; never print or persist it.
fixture.stderr.on('data', () => {});
readline.createInterface({input:fixture.stdout}).on('line', line => {
  let value;
  try { value = JSON.parse(line); } catch { return; }
  for (const field of ['pin','owner','original']) if (value[field]) secrets.add(value[field]);
  if (value.owner) secrets.add(new URL(value.owner).hash.slice('#bootstrap='.length));
  if (waiters.length) waiters.shift().resolve(value); else queue.push(value);
});
function next() {
  if (queue.length) return Promise.resolve(queue.shift());
  if (exited) return Promise.reject(Error('LAN browser fixture exited before its response.'));
  return new Promise((resolve,reject) => {
    const waiter = {resolve:value => {clearTimeout(timer); resolve(value);}, reject};
    const timer = setTimeout(() => {const at=waiters.indexOf(waiter);if(at>=0)waiters.splice(at,1);reject(Error('LAN browser fixture response timed out.'));}, 30000);
    waiters.push(waiter);
  });
}
async function metadata() { fixture.stdin.write('metadata\n'); return next(); }
function redacted(error) {
  let message = error?.message || 'LAN portal browser checks failed.';
  for (const secret of secrets) message = message.replaceAll(secret, '[redacted]');
  return message.replace(/#bootstrap=[^\s'"<>)]*/g, '#bootstrap=[redacted]');
}
async function denied(response) { assert.ok(response.status() >= 400, 'Unauthenticated or client request must not gain owner authority.'); }
async function state(context, base) {const response=await context.request.get(base+'/api/state');assert.equal(response.status(),200);return response.json();}
async function visibleFile(page, name) {await page.getByRole('heading',{name,exact:true}).waitFor();return page.locator('article.item').filter({has:page.getByRole('heading',{name,exact:true})});}

(async () => {
  let browser, owner, client, stranger, ownerProfile;
  try {
    const config = await next();
    browser = await chromium.launch({headless:true});
    ownerProfile=await fs.mkdtemp(path.join(os.tmpdir(),'localshare-owner-browser-'));
    owner = await chromium.launchPersistentContext(ownerProfile,{headless:true});client = await browser.newContext();stranger = await browser.newContext();
    let ownerPage = await owner.newPage(); const clientPage = await client.newPage(), otherPage = await stranger.newPage();
    const pageErrors=[];for(const page of [ownerPage,clientPage,otherPage])page.on('pageerror',error=>pageErrors.push(redacted(error)));
    await otherPage.goto(config.public+'/manage/');
    await otherPage.getByRole('heading',{name:'Host dashboard locked',exact:true}).waitFor();
    assert.ok((await otherPage.locator('#host-login-message').textContent()).startsWith('Open the full owner link printed when the server started'));
    await denied(await stranger.request.get(config.public+'/api/host/state'));

    await ownerPage.goto(config.owner);
    await ownerPage.locator('#host-panel').waitFor({state:'visible'});
    await ownerPage.locator('#workspace').waitFor({state:'visible'});
    assert.equal(new URL(ownerPage.url()).hash,'');
    assert.equal(await ownerPage.locator('#host-address').isDisabled(),true);
    const initial = await state(owner,config.public);assert.equal(initial.role,'host');
    assert.equal(await ownerPage.locator('.host-original').isVisible(),false);
    assert.equal((await owner.request.post(config.public+'/api/host/reference',{headers:{'X-CSRF-Token':initial.csrf},data:{path:config.original}})).status(),403);
    assert.ok((await owner.cookies()).some(cookie=>cookie.name==='localshare_admin'));
    await denied(await owner.request.get(config.control+'/api/state'));
    await ownerPage.reload();await ownerPage.locator('#host-panel').waitFor({state:'visible'});
    assert.ok((await owner.cookies()).find(cookie=>cookie.name==='localshare_admin').expires>Date.now()/1000+300*86400,'Owner cookie must outlive browser sessions.');
    await owner.close();owner=await chromium.launchPersistentContext(ownerProfile,{headless:true});ownerPage=await owner.newPage();
    ownerPage.on('pageerror',error=>pageErrors.push(redacted(error)));
    await ownerPage.goto(config.public);await ownerPage.locator('#host-panel').waitFor({state:'visible'});
    assert.equal(new URL(ownerPage.url()).pathname,'/manage/');

    await ownerPage.locator('#message').fill('LAN owner shared text');await ownerPage.locator('#send-text').click();
    await ownerPage.getByText('LAN owner shared text',{exact:true}).waitFor();
    await ownerPage.locator('#file-input').setInputFiles({name:'LAN owner.bin',mimeType:'application/octet-stream',buffer:Buffer.from('owner original bytes')});
    await visibleFile(ownerPage,'LAN owner.bin');
    await visibleFile(ownerPage,'LAN original.bin');

    await clientPage.goto(config.public);await clientPage.locator('#code').fill(config.pin);
    await clientPage.locator('#device-name').fill('LAN browser client');await clientPage.locator('#pair-form button').click();
    await clientPage.locator('#workspace').waitFor({state:'visible'});
    let clientState=await state(client,config.public);assert.equal(clientState.role,'client');
    const ownerFile=clientState.items.find(item=>item.name==='LAN owner.bin');assert.ok(ownerFile);assert.equal(ownerFile.canDelete,false);
    const original=clientState.items.find(item=>item.name==='LAN original.bin');assert.ok(original.referenced);assert.ok(!JSON.stringify(original).includes(config.original));
    const ownerCard=await visibleFile(clientPage,'LAN owner.bin');assert.equal(await ownerCard.getByRole('button',{name:'Delete',exact:true}).count(),0);
    assert.equal((await client.request.delete(config.public+'/api/items/'+ownerFile.id,{headers:{'X-CSRF-Token':clientState.csrf}})).status(),403);
    await denied(await client.request.get(config.public+'/api/host/state'));
    await denied(await client.request.post(config.public+'/api/host/stop',{headers:{'X-CSRF-Token':clientState.csrf,'X-LocalShare-Role':'host'},data:{role:'host'}}));
    await denied(await client.request.post(config.public+'/api/bootstrap',{headers:{'X-LocalShare':'1'},data:{token:config.pin,role:'host'}}));
    assert.equal((await (await client.request.get(config.public+'/api/state?role=host',{headers:{'X-LocalShare-Role':'host'}})).json()).role,'client');
    await denied(await client.request.get(config.control+'/api/state'));

    await clientPage.locator('#file-input').setInputFiles({name:'LAN client.bin',mimeType:'application/octet-stream',buffer:Buffer.from('client bytes')});
    const clientCard=await visibleFile(clientPage,'LAN client.bin');
    assert.equal(await clientCard.getByRole('button',{name:'Delete',exact:true}).count(),1);
    await clientCard.getByRole('button',{name:'Delete',exact:true}).click();
    await clientPage.getByRole('heading',{name:'LAN client.bin',exact:true}).waitFor({state:'detached'});
    await clientPage.locator('#file-input').setInputFiles({name:'LAN client clear.bin',mimeType:'application/octet-stream',buffer:Buffer.from('client clear bytes')});
    await visibleFile(clientPage,'LAN client clear.bin');await visibleFile(ownerPage,'LAN client clear.bin');
    await ownerPage.locator('#clear-all').click();await ownerPage.locator('#confirm-yes').click();
    await ownerPage.waitForFunction(()=>document.querySelector('#history-count').textContent==='0');
    assert.equal((await fs.readFile(config.original)).length,25100,'Owner Clear preserves referenced originals.');

    await ownerPage.locator('#host-toggle').click();
    await ownerPage.waitForFunction(()=>document.querySelector('#host-toggle').textContent==='Start sharing');
    assert.equal(await ownerPage.locator('#host-panel').isVisible(),true);
    assert.equal(await ownerPage.locator('#host-address').isDisabled(),true);
    assert.equal((await state(owner,config.public)).role,'host');
    const stopped=await (await owner.request.get(config.public+'/api/host/state')).json();assert.equal(stopped.running,false);assert.equal(stopped.lanAdmin,true);
    await denied(await client.request.get(config.public+'/api/state'));
    await ownerPage.locator('#host-toggle').click();
    await ownerPage.waitForFunction(()=>document.querySelector('#host-toggle').textContent==='Stop sharing');
    const fresh=await metadata();
    const repaired=await client.request.post(config.public+'/api/pair',{headers:{'X-LocalShare':'1'},data:{code:fresh.pin,name:'Rejoined client'}});
    assert.equal(repaired.status(),200);assert.equal((await state(client,config.public)).role,'client');

    await otherPage.goto(config.owner);
    await otherPage.getByRole('heading',{name:'Host dashboard locked',exact:true}).waitFor();
    assert.equal(new URL(otherPage.url()).hash,'');await denied(await stranger.request.get(config.public+'/api/state'));
    fixture.stdin.write('restart\n');assert.equal((await next()).restarted,true);
    await ownerPage.goto(config.public);await ownerPage.locator('#host-panel').waitFor({state:'visible'});
    const restored=await state(owner,config.public);assert.equal(restored.role,'host');
    await ownerPage.locator('#message').fill('Still owner after server restart');await ownerPage.locator('#send-text').click();
    await ownerPage.getByText('Still owner after server restart',{exact:true}).waitFor();
    assert.equal(await ownerPage.locator('#disconnect').isVisible(),false,'Automatic remembering has no lock option.');
    await denied(await stranger.request.get(config.public+'/api/state'));
    assert.equal((await owner.request.post(config.public+'/api/logout',{headers:{'X-CSRF-Token':restored.csrf}})).status(),200);
    await ownerPage.reload();await ownerPage.getByRole('heading',{name:'Host dashboard locked',exact:true}).waitFor();
    assert.deepEqual(pageErrors,[]);
    console.log('PASS: automatic persistent owner cookie, actual Chromium process close/reopen with private profile, real server restart and bare IP redirect, authenticated mutation after restart, stranger/client/replay denial, ownership/Clear/Stop/re-pairing, explicit API revocation.');
  } finally {
    for (const context of [owner,client,stranger]) if(context)await context.close();
    if(browser)await browser.close();
    if(ownerProfile && path.dirname(ownerProfile)===path.resolve(os.tmpdir()) && path.basename(ownerProfile).startsWith('localshare-owner-browser-'))await fs.rm(ownerProfile,{recursive:true,force:true});
    if(!exited)fixture.stdin.write('stop\n');
    const code=await Promise.race([ended,new Promise(resolve=>setTimeout(()=>resolve('timeout'),10000))]);
    if(code==='timeout'){fixture.kill();throw Error('LAN browser fixture did not stop cleanly.');}
    assert.equal(code,0,'LAN browser fixture must release its temporary workspace.');
  }
})().catch(error=>{console.error(redacted(error));if(!exited)fixture.kill();process.exitCode=1;});
