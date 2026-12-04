'use strict';
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const crypto = require('node:crypto');
const zlib = require('node:zlib');
const url = process.env.LOCALSHARE_URL || 'http://127.0.0.1:8080';
const pin = process.env.LOCALSHARE_PIN;
if (!pin) throw Error('Set LOCALSHARE_PIN to a fresh code from the test phone.');
const out = process.env.LOCALSHARE_TEST_OUTPUT || path.join(__dirname, 'test-output');
const hash = data => crypto.createHash('sha256').update(data).digest('hex');
function png(width, height) {
  function crc(data) { let c = 0xffffffff; for (const byte of data) { c ^= byte; for (let k=0;k<8;k++) c = c & 1 ? 0xedb88320 ^ c >>> 1 : c >>> 1; } return (c ^ 0xffffffff) >>> 0; }
  function chunk(name,data) { const type=Buffer.from(name), n=Buffer.alloc(4), checksum=Buffer.alloc(4); n.writeUInt32BE(data.length); checksum.writeUInt32BE(crc(Buffer.concat([type,data]))); return Buffer.concat([n,type,data,checksum]); }
  const header=Buffer.alloc(13); header.writeUInt32BE(width); header.writeUInt32BE(height,4); header[8]=8; header[9]=2;
  const pixels=Buffer.alloc(height*(1+width*3)); for(let y=0;y<height;y++)for(let x=0;x<width;x++){const i=y*(1+width*3)+1+x*3;pixels[i]=69;pixels[i+1]=125;pixels[i+2]=92;}
  return Buffer.concat([Buffer.from([137,80,78,71,13,10,26,10]),chunk('IHDR',header),chunk('IDAT',zlib.deflateSync(pixels)),chunk('IEND',Buffer.alloc(0))]);
}
(async () => {
  await fs.mkdir(out,{recursive:true});
  const browser=await chromium.launch({headless:true});
  const contexts=[], errors=[];
  try {
    async function paired(name, options={}) {
      const context=await browser.newContext({viewport:{width:1440,height:1050},acceptDownloads:true,...options}); contexts.push(context);
      const page=await context.newPage(); page.on('pageerror',e=>errors.push(e.message));
      await page.goto(url); await page.locator('#code').fill(pin); await page.locator('#device-name').fill(name);
      await page.getByRole('button',{name:'Connect',exact:false}).click(); await page.locator('#workspace').waitFor({state:'visible',timeout:15000});
      return {page,context};
    }
    const {page,context}=await paired('Browser smoke desktop');
    const second=await paired('Browser smoke second device');
    // The QR link uses this same fragment path. A PIN exercises the browser branch;
    // the JVM pairing test independently verifies the random-token credential.
    const qrContext=await browser.newContext({acceptDownloads:true});contexts.push(qrContext);
    const qrPage=await qrContext.newPage();qrPage.on('pageerror',e=>errors.push(e.message));
    await qrPage.goto(`${url}/#${pin}`);await qrPage.locator('#workspace').waitFor({state:'visible',timeout:15000});
    assert.equal(new URL(qrPage.url()).hash,'','Pairing fragment must be removed from browser history');
    await qrPage.locator('#disconnect').click();await qrPage.locator('#pair-panel').waitFor({state:'visible'});
    const text=`Browser smoke ${Date.now()} <img src=x onerror=alert(1)>`;
    await page.locator('#message').fill(text); await page.locator('#send-text').click();
    await second.page.getByText(text,{exact:true}).waitFor({timeout:15000});
    assert.equal(await second.page.locator('img[src="x"]').count(),0,'Text must not become HTML');
    const binaryName=`browser-smoke-${Date.now()}.bin`, imageName=`browser-smoke-${Date.now()}.png`;
    const data=Buffer.alloc(512*1024); for(let i=0;i<data.length;i++)data[i]=i%251;
    await page.locator('#file-input').setInputFiles({name:binaryName,mimeType:'application/octet-stream',buffer:data});
    const card=page.locator('article').filter({has:page.getByRole('heading',{name:binaryName,exact:true})}).first(); await card.waitFor({timeout:15000});
    const stateA=await (await context.request.get(`${url}/api/state`)).json();
    const stateB=await (await second.context.request.get(`${url}/api/state`)).json();
    const fileA=stateA.items.find(i=>i.name===binaryName);
    assert.equal(fileA.canDelete,true);
    assert.equal(stateB.items.find(i=>i.id===fileA.id).canDelete,false);
    const denied=await second.context.request.delete(`${url}/api/items/${fileA.id}`,{headers:{'X-CSRF-Token':stateB.csrf}});
    assert.equal(denied.status(),403,'A client must not delete another client file through the API');
    assert.equal((await second.context.request.delete(`${url}/api/items`,{headers:{'X-CSRF-Token':stateB.csrf}})).status(),403);
    await page.reload();await page.locator('#workspace').waitFor({state:'visible'});
    const stateReloaded=await (await context.request.get(`${url}/api/state`)).json();
    assert.equal(stateReloaded.csrf,stateA.csrf,'Reload preserves session identity');
    assert.equal(stateReloaded.clients,stateA.clients,'Reload must not create another client');
    const downloadPromise=page.waitForEvent('download'); await card.getByRole('link',{name:'Download'}).click(); const download=await downloadPromise;
    assert.equal(hash(await fs.readFile(await download.path())),hash(data),'Original binary download must match');
    await card.getByRole('checkbox').check(); const archivePromise=page.waitForEvent('download'); await page.locator('#download-selected').click();
    const archive=await archivePromise; const archiveBytes=await fs.readFile(await archive.path()); assert.equal(archiveBytes.readUInt32LE(0),0x04034b50,'ZIP header');
    const picture=png(96,64);
    await page.locator('#file-input').setInputFiles({name:imageName,mimeType:'image/png',buffer:picture});
    const imageCard=page.locator('article').filter({has:page.getByRole('heading',{name:imageName,exact:true})}).first();
    await imageCard.waitFor(); await imageCard.locator('img').evaluate(img=>img.decode());
    assert.equal(await imageCard.locator('img').evaluate(img=>img.naturalWidth/img.naturalHeight),1.5,'Image aspect ratio');
    // Exercise unavailable-Clipboard-API branches without reading or overwriting the user's OS clipboard.
    await page.evaluate(()=>{Object.defineProperty(window,'isSecureContext',{value:false,configurable:true});document.execCommand=()=>false;});
    await imageCard.getByRole('button',{name:'Copy image'}).click(); assert.match(await page.locator('#toast').innerText(),/secure browser context/);
    const textCard=page.locator('article').filter({has:page.getByText(text,{exact:true})}); await textCard.getByRole('button',{name:'Copy text'}).click();
    await page.locator('#copy-dialog').waitFor({state:'visible'}); assert.equal(await page.locator('#copy-fallback').inputValue(),text); await page.locator('#copy-close').click();
    await page.evaluate(()=>{document.activeElement?.blur();const data=new DataTransfer();data.setData('text/plain','Synthetic paste event');document.dispatchEvent(new ClipboardEvent('paste',{clipboardData:data,bubbles:true,cancelable:true}));});
    assert.match(await page.locator('#message').inputValue(),/Synthetic paste event/);
    await context.setOffline(true);
    await second.page.locator('#message').fill('Reconnected history'); await second.page.locator('#send-text').click();
    await context.setOffline(false); await page.getByText('Reconnected history',{exact:true}).waitFor({timeout:20000});
    await page.screenshot({path:path.join(out,'web-desktop.png'),fullPage:true,animations:'disabled'});
    await page.setViewportSize({width:390,height:844});
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true,'Mobile viewport must not overflow');
    await page.screenshot({path:path.join(out,'web-mobile.png'),fullPage:true,animations:'disabled'});
    await page.emulateMedia({colorScheme:'dark'}); await page.screenshot({path:path.join(out,'web-dark.png'),fullPage:true,animations:'disabled'});
    await second.page.locator('#disconnect').click(); await second.page.locator('#pair-panel').waitFor({state:'visible'});
    assert.deepEqual(errors,[],'No uncaught browser errors');
    console.log('PASS: pairing, fragment auto-pairing, two clients, ownership/API delete denial, reload identity, SSE, XSS-as-text, binary integrity, ZIP download, image aspect ratio, clipboard fallbacks, paste handler, reconnect, responsive light/dark UI and logout.');
  } finally { for(const context of contexts)await context.close();await browser.close(); }
})().catch(error=>{console.error(error);process.exitCode=1;});
