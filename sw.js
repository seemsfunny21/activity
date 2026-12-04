const CACHE = "activity-shell-v6-centered-text";
const ROOT = new URL("./", self.location.href);
const paths = ["./","index.html","core.js","adapters.js","vault.js","manifest.webmanifest","icon.svg"];
const urls = paths.map(p=>new URL(p,ROOT).href);
self.addEventListener("install", e=>e.waitUntil(caches.open(CACHE).then(c=>c.addAll(urls)).then(()=>self.skipWaiting())));
self.addEventListener("activate", e=>e.waitUntil((async()=>{for(const k of await caches.keys())if(k.startsWith("activity-shell-")&&k!==CACHE)await caches.delete(k);await self.clients.claim();})()));
self.addEventListener("fetch", e=>{
 const r=e.request;
 if(r.method!=="GET"||!urls.includes(r.url))return;
 e.respondWith((async()=>{const c=await caches.open(CACHE);try{const response=await fetch(r);if(response.ok)await c.put(r,response.clone());return response;}catch(err){const cached=await c.match(r);if(cached)return cached;throw err;}})());
});
