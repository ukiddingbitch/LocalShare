/* Spawn a real isolated Python server. IPC credentials are kept in memory and never logged. */
const {chromium}=require('playwright');
const {spawn}=require('node:child_process'), readline=require('node:readline'), fs=require('node:fs/promises'), assert=require('node:assert/strict');
const path=require('node:path'),ROOT=path.resolve(__dirname,'..');
const python=process.env.LOCALSHARE_TEST_PYTHON||(process.platform==='win32'?'python':'python3');
const fixture=spawn(python,['-I','-S','-u',path.join(__dirname,'host_fixture.py')],{stdio:['pipe','pipe','pipe'],windowsHide:true});
const queue=[],waiters=[];let diagnostics='';
readline.createInterface({input:fixture.stdout}).on('line',line=>{try{const value=JSON.parse(line);if(waiters.length)waiters.shift()(value);else queue.push(value);}catch{}});
fixture.stderr.on('data',data=>{diagnostics+=data.toString();});
function next(){return queue.length?Promise.resolve(queue.shift()):new Promise((resolve,reject)=>{const timeout=setTimeout(()=>reject(Error('Fixture startup/control response timed out')),30000);waiters.push(value=>{clearTimeout(timeout);resolve(value);});});}
async function meta(command){fixture.stdin.write(command+'\n');return next();}
async function runClientSuite(config){
 const env={...process.env,NODE_PATH:process.env.NODE_PATH||path.join(__dirname,'node_modules'),LOCALSHARE_URL:config.public,LOCALSHARE_PIN:config.pin,LOCALSHARE_TEST_OUTPUT:path.join(ROOT,'build/browser-results/public')};
 const child=spawn(process.execPath,[path.join(__dirname,'browser-smoke.cjs')],{env,stdio:['ignore','pipe','pipe'],windowsHide:true});
 let output='';child.stdout.on('data',data=>output+=data);child.stderr.on('data',data=>output+=data);const code=await new Promise(resolve=>child.on('close',resolve));assert.equal(code,0,output);console.log(output.trim());
}
(async()=>{
 const config=await next(),browser=await chromium.launch({headless:true}),owner=await browser.newContext(),guest=await browser.newContext();
 const page=await owner.newPage(),errors=[];page.on('pageerror',e=>errors.push(e.message));
 try{
  await page.goto(config.control);await page.locator('#host-panel').waitFor({state:'visible',timeout:15000});await page.locator('#workspace').waitFor({state:'visible'});assert.equal(new URL(page.url()).hash,'');
  assert.equal((await owner.request.get(config.public+'/api/state')).status(),401,'Host cookie must not authenticate to public listener');
  assert.equal((await guest.request.get(new URL(config.control).origin+'/api/host/state')).status(),401,'Unauthenticated control cannot disclose PIN/devices');
  const controlOrigin=new URL(config.control).origin,hostState=await (await owner.request.get(controlOrigin+'/api/state')).json();assert.equal(hostState.role,'host');
  await page.locator('#message').fill('Actual Python browser host text');await page.locator('#send-text').click();await page.getByText('Actual Python browser host text',{exact:true}).waitFor();
  await page.locator('.host-original summary').click();await page.locator('#host-reference').fill(config.original);await page.locator('#host-reference-form button').click();await page.getByRole('heading',{name:'Browser original.bin',exact:true}).waitFor();
  const qr=await owner.request.get(controlOrigin+'/api/host/qr');assert.equal(qr.status(),200);assert.equal(qr.headers()['content-type'].split(';')[0],'image/png');assert.ok((await qr.body()).length<65536);
  const joined=await guest.request.post(config.public+'/api/pair',{headers:{'X-LocalShare':'1'},data:{code:config.pin,name:'Browser management check'}});assert.equal(joined.status(),200);
  const guestState=await (await guest.request.get(config.public+'/api/state')).json();assert.equal(guestState.role,'client');
  assert.equal((await guest.request.get(controlOrigin+'/api/state')).status(),401,'Public client cookie must not authenticate to control listener');
  const originalItem=guestState.items.find(item=>item.name==='Browser original.bin');assert.equal(originalItem.canDelete,false);assert.equal(originalItem.referenced,true);assert.ok(!JSON.stringify(originalItem).includes(config.original));
  assert.equal((await guest.request.delete(config.public+'/api/items/'+originalItem.id,{headers:{'X-CSRF-Token':guestState.csrf}})).status(),403);
  assert.equal((await guest.request.post(config.public+'/api/host/stop',{headers:{'X-CSRF-Token':guestState.csrf}})).status(),404);
  await page.locator('#host-client-list button').first().waitFor();await page.locator('#host-client-list button').first().click();
  await page.waitForFunction(()=>document.querySelector('#host-devices').hidden);assert.equal((await guest.request.get(config.public+'/api/state')).status(),401);
  await page.locator('#host-renew').click();await page.waitForTimeout(300);const fresh=await meta('metadata');
  await runClientSuite(fresh);
  await page.locator('#clear-all').click();await page.locator('#confirm-yes').click();await page.waitForFunction(()=>document.querySelector('#history-count').textContent==='0');
  assert.equal((await fs.readFile(config.original)).length,25100,'Host Clear preserves the original reference source');
  await page.locator('#host-toggle').click();await page.waitForFunction(()=>document.querySelector('#host-toggle').textContent==='Start sharing');
  assert.equal(await page.locator('#host-invitation').isVisible(),false);assert.equal((await owner.request.get(controlOrigin+'/api/state')).status(),200,'Stopping sharing keeps control dashboard alive');
  await fs.mkdir(path.join(ROOT,'build/browser-results/host'),{recursive:true});await page.setViewportSize({width:1280,height:1000});await page.screenshot({path:path.join(ROOT,'build/browser-results/host/host-stopped.png'),fullPage:true});
  await page.locator('#disconnect').click();await page.getByRole('heading',{name:'Host dashboard locked',exact:true}).waitFor();assert.equal(await page.locator('#workspace').isVisible(),false);
  const reopened=await meta('reopen');await page.goto(reopened.control);await page.locator('#host-panel').waitFor({state:'visible'});assert.equal(new URL(page.url()).hash,'');
  assert.deepEqual(errors,[]);console.log('PASS: actual Python host dashboard bootstrap/control-public cookie isolation, host text/no-copy reference/QR, client revoke, remote control denial, host Clear preserves original, stopped sharing leaves local control, lock/reopen.');
 }finally{await owner.close();await guest.close();await browser.close();fixture.stdin.write('stop\n');const ended=await Promise.race([new Promise(resolve=>fixture.on('close',code=>resolve(code))),new Promise(resolve=>setTimeout(()=>resolve('timeout'),10000))]);assert.equal(ended,0,'Fixture must stop and release its workspace');}
})().catch(error=>{console.error(error.message);fixture.kill();process.exitCode=1;});
