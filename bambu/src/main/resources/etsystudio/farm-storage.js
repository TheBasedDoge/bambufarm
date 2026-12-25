/* Farm storage for the Thumbnail Generator. Added to the page by the farm's Thumbnails tab (ThumbnailsView), before the app's
   own script, so the app keeps its work on the farm PC instead of in this browser. The app itself is unchanged: it
   still calls localStorage and indexedDB, and this file answers those calls from the farm.

   - localStorage: the app's five keys (presets, text suggestions, guides, folded sections, JPG/PNG) are read from a snapshot
     the farm put in the page (window.__ETSY_KV) and written back to /_etsystudio/kv/. Other keys stay in the browser.
   - indexedDB 'etsy_studio': its 'meta' store's session and its 'blobs' store (photos and cutouts) are kept on the
     farm, in the open project (window.__ETSY_PROJECT): /_etsystudio/p/<project>/session, .../blob/... The chosen export folder is a handle that only means
     something to this browser, so it stays in this browser (a real IndexedDB, 'etsy_studio_local').
     Only the operations the app uses are implemented: put, get, delete, clear, getAllKeys. */
(function () {
  'use strict';
  const API = '/_etsystudio';
  const PROJECT = '/p/' + encodeURIComponent(window.__ETSY_PROJECT || '');
  const HDR = { 'X-EtsyStudio': '1' };
  const KV = Object.assign({}, window.__ETSY_KV || {});
  const KEYS = new Set(['etsy_studio_presets_v1', 'etsy_studio_recent_v1', 'etsy_studio_guides', 'etsy_studio_collapsed',
    'etsy_studio_format']);
  const realLS = window.localStorage;
  const realIDB = window.indexedDB;
  let warned = false;

  function complain(what, err) {
    console.warn('farm storage:', what, err);
    if (!warned && typeof window.toast === 'function') {
      warned = true;
      try { window.toast('⚠ Could not save to the farm (' + what + '). Check you are still logged in.'); } catch (e) { /* ignore */ }
    }
  }

  async function call(method, path, body, type) {
    const opts = { method, headers: Object.assign({}, HDR), credentials: 'same-origin' };
    if (body !== undefined) {
      opts.body = body;
      if (type) opts.headers['Content-Type'] = type;
      // a save started as the tab closes must survive it; keepalive bodies are limited to 64 KB
      if (typeof body === 'string' && body.length < 60000) opts.keepalive = true;
    }
    const r = await fetch(API + path, opts);
    if (!r.ok && r.status !== 404 && r.status !== 204) throw new Error(method + ' ' + path + ' -> ' + r.status);
    return r;
  }

  // ---------------- localStorage ----------------
  const ls = {
    getItem(k) { return KEYS.has(k) ? (Object.prototype.hasOwnProperty.call(KV, k) ? KV[k] : null) : realLS.getItem(k); },
    setItem(k, v) {
      if (!KEYS.has(k)) return realLS.setItem(k, v);
      v = String(v); KV[k] = v;
      call('PUT', '/kv/' + encodeURIComponent(k), v, 'text/plain; charset=utf-8').catch(e => complain(k, e));
    },
    removeItem(k) {
      if (!KEYS.has(k)) return realLS.removeItem(k);
      delete KV[k];
      call('DELETE', '/kv/' + encodeURIComponent(k)).catch(e => complain(k, e));
    },
    clear() { realLS.clear(); },
    key(i) { return realLS.key(i); },
    get length() { return realLS.length; }
  };
  Object.defineProperty(window, 'localStorage', { configurable: true, get: () => ls });

  // ---------------- this browser's own small IndexedDB, for the export folder handle ----------------
  let localDb = null;
  function local() {
    if (!localDb) localDb = new Promise((res, rej) => {
      const r = realIDB.open('etsy_studio_local', 1);
      r.onupgradeneeded = () => r.result.createObjectStore('kv');
      r.onsuccess = () => res(r.result); r.onerror = () => rej(r.error);
    });
    return localDb;
  }
  function localOp(mode, fn) {
    return local().then(d => new Promise((res, rej) => {
      const t = d.transaction('kv', mode), q = fn(t.objectStore('kv'));
      t.oncomplete = () => res(q && q.result); t.onerror = t.onabort = () => rej(t.error);
    }));
  }

  // ---------------- the farm-backed 'etsy_studio' database ----------------
  async function blobOf(id, kind) {
    const r = await call('GET', PROJECT + '/blob/' + encodeURIComponent(id) + '/' + kind);
    return r.status === 200 ? await r.blob() : null;
  }
  async function putBlob(id, kind, blob) {
    if (!blob) return call('DELETE', PROJECT + '/blob/' + encodeURIComponent(id) + '/' + kind);
    return call('PUT', PROJECT + '/blob/' + encodeURIComponent(id) + '/' + kind, blob, blob.type || 'application/octet-stream');
  }

  const ops = {
    meta: {
      async put(value, key) {
        if (key === 'session') return call('PUT', PROJECT + '/session', JSON.stringify(value), 'application/json');
        return localOp('readwrite', s => s.put(value, key));
      },
      async get(key) {
        if (key === 'session') {
          const r = await call('GET', PROJECT + '/session');
          return r.status === 200 ? await r.json() : undefined;
        }
        return localOp('readonly', s => s.get(key));
      },
      async delete(key) {
        if (key === 'session') return call('PUT', PROJECT + '/session', '{}', 'application/json');
        return localOp('readwrite', s => s.delete(key));
      },
      async clear() { await call('PUT', PROJECT + '/session', '{}', 'application/json'); },
      async getAllKeys() { return ['session']; }
    },
    blobs: {
      async put(rec) {
        const id = String(rec.id);
        await putBlob(id, 'orig', rec.blob);
        await putBlob(id, 'cut', rec.cut || null);
      },
      async get(id) {
        const blob = await blobOf(String(id), 'orig');
        if (!blob) return undefined;
        const cut = await blobOf(String(id), 'cut');
        return { id, blob, cut };
      },
      async delete(id) { await call('DELETE', PROJECT + '/blob/' + encodeURIComponent(String(id))); },
      async clear() { await call('DELETE', PROJECT + '/blobs'); },
      async getAllKeys() {
        const r = await call('GET', PROJECT + '/blobs');
        // the app's ids are numbers (Date.now()+Math.random()); text round-trips them exactly
        return (await r.json()).map(Number);
      }
    }
  };

  function transaction(storeName) {
    const pending = [];
    const tx = { oncomplete: null, onerror: null, onabort: null, error: null };
    const impl = ops[storeName];
    tx.objectStore = () => {
      const store = {};
      for (const name of Object.keys(impl)) {
        store[name] = (...args) => {
          const req = { result: undefined, error: null };
          pending.push(impl[name](...args).then(v => { req.result = v; }));
          return req;
        };
      }
      return store;
    };
    // the app sets oncomplete right after queuing its requests, so finish on a later turn
    setTimeout(() => {
      Promise.all(pending).then(() => { if (tx.oncomplete) tx.oncomplete(); },
        e => { tx.error = e; complain(storeName, e); if (tx.onerror) tx.onerror(); });
    }, 0);
    return tx;
  }

  const farmDb = { transaction, close() {}, objectStoreNames: { contains: n => n in ops } };
  const idb = {
    open(name, version) {
      if (name !== 'etsy_studio') return realIDB.open(name, version);
      const req = { result: farmDb, error: null, onsuccess: null, onerror: null, onupgradeneeded: null };
      setTimeout(() => { if (req.onsuccess) req.onsuccess({ target: req }); }, 0);
      return req;
    },
    deleteDatabase(name) { return realIDB.deleteDatabase(name); },
    cmp(a, b) { return realIDB.cmp(a, b); },
    databases() { return realIDB.databases ? realIDB.databases() : Promise.resolve([]); }
  };
  Object.defineProperty(window, 'indexedDB', { configurable: true, get: () => idb });
  window.__ETSY_FARM_STORAGE = true;
})();
