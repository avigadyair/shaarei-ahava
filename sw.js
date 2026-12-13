// Network first for the page (so updates arrive), cache as offline fallback.
const C='sha-v3';
self.addEventListener('install',e=>{e.waitUntil(caches.open(C).then(c=>c.addAll(['./','index.html','lib/html2canvas.min.js','lib/jspdf.umd.min.js','manifest.webmanifest','icons/icon-192.png'])));self.skipWaiting()});
self.addEventListener('activate',e=>e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k!==C).map(k=>caches.delete(k)))).then(()=>self.clients.claim())));
self.addEventListener('fetch',e=>{if(e.request.method!=='GET'||new URL(e.request.url).origin!==location.origin)return;
  const net=new Promise((ok,no)=>{setTimeout(()=>no(new Error('timeout')),6000);fetch(e.request).then(ok,no)});
  e.respondWith(net.then(r=>{
    // שומרים רק תשובה תקינה — לא דף שגיאה או דף של סינון
    if(r.ok&&r.type==='basic'){const cp=r.clone();caches.open(C).then(c=>c.put(e.request,cp))}
    return r}).catch(async()=>(await caches.match(e.request,{ignoreSearch:true}))||(e.request.mode==='navigate'?caches.match('index.html'):Response.error())))});
