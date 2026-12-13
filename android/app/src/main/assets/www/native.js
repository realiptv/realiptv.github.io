/* REAL IPTV — ponte com o app Android (TV e celular).
   No programa de Windows este arquivo não faz nada (window.RealNative não existe). */
(function () {
  const N = window.RealNative;
  if (!N || window.streambox) return;
  let info = {};
  try { info = JSON.parse(N.info()); } catch (e) {}
  const H = document.documentElement;
  H.classList.add('is-native');
  if (info.isTV) {
    H.classList.add('is-tv');
    // TV: desenha a tela como num monitor de PC (1366 de largura) e amplia para a TV
    const m = document.querySelector('meta[name=viewport]');
    if (m && !window.__noViewport) m.setAttribute('content', 'width=1366, user-scalable=no');   // Samsung: a tela já é 1920, não amplia
  }
  const NAT = location.origin + '/native';

  /* chamadas assíncronas: o Android responde em window.__natCb(id, resultado) */
  let seq = 0; const cbs = {};
  window.__natCb = (id, res) => { const f = cbs[id]; delete cbs[id]; if (f) f(res); };
  const call = (fn, ...args) => new Promise(r => { const id = ++seq; cbs[id] = r; try { N[fn](id, ...args); } catch (e) { delete cbs[id]; r({ ok: false, status: 0, error: String(e) }); } });

  let updCb = null;
  window.__natUpd = d => { if (updCb) updCb(d); };
  /* cobrança da loja (só na versão do Google Play) */
  let storeCb = null, storeQ = [];
  window.__natStore = d => { if (storeCb) storeCb(d); else storeQ.push(d); };

  /* ---------- Player nativo (ExoPlayer) com a mesma "cara" de um <video> ---------- */
  class NativeVideo extends EventTarget {
    constructor(el) {
      super();
      // o Android desenha um "play" cinza no <video> vazio, que tampava o vídeo de verdade: deixa invisível
      try { el.setAttribute('poster', 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7'); el.removeAttribute('controls'); el.style.opacity = '0'; } catch (e) {}
      this.el = el; this._src = ''; this.paused = true; this._t = 0; this._d = NaN; this._buf = 0;
      this._vol = 1; this._muted = false; this.error = null; this._key = ''; this._holes = [];
      window.__natEv = e => this._ev(e);
      const loop = () => { this._rect(false); setTimeout(loop, this._src ? 120 : 500); };
      loop();
      window.addEventListener('resize', () => this._rect(true));
    }
    addEventListener(t, f, o) { if (t === 'click' || t === 'dblclick') return this.el.addEventListener(t, f, o); super.addEventListener(t, f, o); }
    get src() { return this._src; }
    set src(v) { this._src = v || ''; }
    getAttribute(n) { return n === 'src' ? (this._src || null) : this.el.getAttribute(n); }
    removeAttribute(n) {
      if (n !== 'src') return this.el.removeAttribute(n);
      if (this._src) { this._src = ''; N.stop(); }
      this.paused = true; this._t = 0; this._d = NaN; this._buf = 0; this.error = null; this._rect(true);
    }
    load() {
      if (!this._src) return;
      this.error = null; this.paused = false; this._t = 0; this._d = NaN; this._buf = 0;
      let live = false, st = {};
      try { const A = window.__app; live = !!(A.P && A.P.live); st = A.settings; } catch (e) {}
      N.open(this._src, JSON.stringify({ live, buffer: +st.liveBuffer || 15, timeout: (+st.timeout || 12) * 1000, ua: st.ua || 'auto', vmode: st.videoMode || 'auto' }));
      this._rect(true);
    }
    play() { if (this._src && this.paused) { this.paused = false; N.resume(); this._fire('play'); } return Promise.resolve(); }
    pause() { if (!this.paused) { this.paused = true; N.pause(); this._fire('pause'); } }
    get currentTime() { return this._t; }
    set currentTime(v) { this._t = +v || 0; N.seek(Math.round(this._t * 1000)); }
    get duration() { return this._d; }
    get buffered() { const a = this._t, b = this._t + this._buf; return { length: this._buf > 0 ? 1 : 0, start: () => a, end: () => b }; }
    get volume() { return this._vol; }
    set volume(v) { this._vol = Math.max(0, Math.min(1, +v)); N.setVolume(this._muted ? 0 : this._vol); this._fire('volumechange'); }
    get muted() { return this._muted; }
    set muted(v) { this._muted = !!v; N.setVolume(this._muted ? 0 : this._vol); this._fire('volumechange'); }
    canPlayType() { return 'probably'; }
    requestPictureInPicture() { N.pip(); return Promise.resolve(); }
    _fire(t) { this.dispatchEvent(new Event(t)); }
    _ev(e) {
      switch (e.type) {
        case 'tick': this._t = e.pos / 1000; this._d = e.dur > 0 ? e.dur / 1000 : (e.live ? Infinity : NaN); this._buf = Math.max(0, e.buf / 1000); this._fire('timeupdate'); break;
        case 'meta': this._d = e.dur > 0 ? e.dur / 1000 : (e.live ? Infinity : NaN); this._fire('durationchange'); this._fire('loadedmetadata'); break;
        case 'playing': this.paused = false; this._fire('playing'); this._fire('canplay'); break;
        case 'waiting': this._fire('waiting'); break;
        case 'ended': this.paused = true; this._fire('ended'); break;
        case 'error': this.error = { code: e.code || 4, reason: e.reason || '' }; this._fire('error'); break;
      }
    }
    // Informa ao Android onde o vídeo deve aparecer e deixa a área "vazada" para ele aparecer por baixo
    _rect(force) {
      const r = this.el.getBoundingClientRect();
      const vis = !!this._src && r.width > 2 && r.height > 2 && this.el.getClientRects().length > 0;
      const key = vis ? [r.left, r.top, r.width, r.height].map(Math.round).join(',') : '0';
      if (!force && key === this._key) return;
      this._key = key;
      this._holes.forEach(x => x.classList.remove('nat-hole', 'nat-solo-root')); this._holes = [];
      H.classList.remove('nat-solo');
      if (vis) {
        let solo = null;
        for (let p = this.el.parentElement; p; p = p.parentElement) {
          p.classList.add('nat-hole'); this._holes.push(p);
          if (!solo && p !== document.body && p !== H && getComputedStyle(p).position === 'fixed') solo = p;
        }
        // tela cheia / filme: esconde o resto da tela para não ficar por cima do vídeo
        if (solo) { solo.classList.add('nat-solo-root'); H.classList.add('nat-solo'); }
        N.setRect(r.left, r.top, r.width, r.height, window.innerWidth);
      } else N.setRect(0, 0, 0, 0, window.innerWidth);
    }
  }

  window.streambox = {
    isApp: true, native: true, isTV: !!info.isTV, proxyPort: 0, hasFFmpeg: false,
    appVersion: info.version || '',
    device: info.mac ? { mac: info.mac, key: info.key, platform: info.platform, firstRun: info.firstRun } : null,
    makeVideo: el => new NativeVideo(el),
    setUA: mode => { try { N.setUA(mode || 'auto'); } catch (e) {} },
    quit: () => N.quit(),
    setFullscreen: on => { try { N.setFullscreen(!!on); } catch (e) {} },
    setResize: mode => { try { N.setResize(mode || 'fit'); } catch (e) {} },
    http: (method, url, body) => call('http', method, url, body || ''),
    fetchText: async url => {
      try {
        const r = await fetch(NAT + '/get?u=' + encodeURIComponent(url), { cache: 'no-store' });
        if (r.headers.get('x-ok') === '1') return { ok: true, text: await r.text() };
        return { ok: false, status: +r.headers.get('x-status') || 0, error: decodeURIComponent(r.headers.get('x-error') || '') };
      } catch (e) { return { ok: false, status: 0, error: String(e) }; }
    },
    epgLoad: async ({ url, ids = [], names = [], force = false }) => {
      try {
        N.epgPrepare(JSON.stringify({ ids, names }));
        const r = await fetch(NAT + '/epg?u=' + encodeURIComponent(url) + '&force=' + (force ? 1 : 0), { cache: 'no-store' });
        return await r.json();
      } catch (e) { return { ok: false, error: String(e) }; }
    },
    epgFor: (tid, name, hours) => { try { return JSON.parse(N.epgFor(tid || '', name || '', hours || 12)); } catch (e) { return []; } },
    checkUpdate: () => N.checkUpdate(true),
    applyUpdate: async () => { N.applyUpdate(); return true; },
    onUpdate: cb => { updCb = cb; },
    store: !!info.store,
    storeBuy: () => { try { N.storeBuy(); } catch (e) {} },
    storeRestore: () => { try { N.storeRestore(); } catch (e) {} },
    storeConsume: t => { try { N.storeConsume(t); } catch (e) {} },
    onStore: cb => { storeCb = cb; const q = storeQ; storeQ = []; q.forEach(cb); }
  };

  /* ---------- Controle remoto (TV): setas movem o foco, OK confirma ---------- */
  const $ = s => document.querySelector(s);
  const visible = el => { if (!el || el.disabled) return false; const r = el.getBoundingClientRect(); if (r.width < 2 || r.height < 2) return false; const cs = getComputedStyle(el); return cs.visibility !== 'hidden' && cs.display !== 'none' && el.getClientRects().length > 0; };
  const shown = sel => { const e = $(sel); return e && !e.classList.contains('hidden'); };
  function scope() {
    if (shown('#modal')) return $('#modalBox');
    if (shown('#activate')) return $('#activate');
    if (shown('#vod')) return $('#vod');
    const side = document.querySelector('.side.open'); if (side) return side;
    return document.body;
  }
  const SEL = 'button, a[href], input, select, textarea, [tabindex]:not([tabindex="-1"])';
  function candidates() {
    const root = scope();
    let list = [...root.querySelectorAll(SEL)].filter(el => visible(el) && !el.closest('.hidden') && !(root === document.body && el.closest('#modal, #activate, #vod')));
    // TV ao vivo: o controle anda só pelas pastas (categorias) e pelos canais — nunca pelo player ao lado
    const app = window.__app;
    if (info.isTV && root === document.body && app && app.S.view === 'live') list = list.filter(el => el.closest('#liveSide .cat-list') || el.closest('#listItems') || el.closest('#liveQual'));
    return list;
  }
  function focusEl(el) { if (!el) return false; el.focus({ preventScroll: true }); el.scrollIntoView({ block: 'nearest', inline: 'nearest' }); return true; }
  let lastRow = null;   // último canal com o destaque na lista (TV ao vivo)
  document.addEventListener('focusin', e => { const t = e.target; if (t && t.classList && t.classList.contains('row') && t.dataset.i != null) lastRow = t.dataset.i; });
  function focusListRow() {
    const items = $('#listItems'); if (!items || !items.offsetParent) return false;
    let el = lastRow != null && items.querySelector(`.row[data-i="${lastRow}"]`);
    if (!el) {   // o canal saiu da tela: pega o primeiro canal visível, sem mexer na rolagem
      const lr = $('#list').getBoundingClientRect();
      el = [...items.querySelectorAll('.row')].find(r => { const b = r.getBoundingClientRect(); return b.top >= lr.top - 2 && b.bottom <= lr.bottom + 2; });
    }
    if (el) { el.focus({ preventScroll: true }); return true; }
    return false;
  }
  function defaultFocus() {
    const root = scope();
    try { if (root === document.body && window.__app.S.view === 'live' && lastRow != null && focusListRow()) return true; } catch (e) {}
    for (const sel of ['[data-a="ok"]', '[data-a="now"]', '.g-p.on', '.row.active', '#v-live .row', '.tile.big', '.card', '.cat.active', '#urlInput', '.btn-primary']) {
      const el = [...root.querySelectorAll(sel)].find(x => visible(x) && !x.closest('.hidden'));
      if (el) return focusEl(el);
    }
    return focusEl(candidates()[0]);
  }
  function moveSpatial(dir) {
    const cur = document.activeElement;
    if (!cur || cur === document.body || !visible(cur) || !scope().contains(cur)) return defaultFocus();
    const a = cur.getBoundingClientRect(), ax = a.left + a.width / 2, ay = a.top + a.height / 2;
    let best = null, bestD = Infinity;
    for (const el of candidates()) {
      if (el === cur || cur.contains(el)) continue;
      const b = el.getBoundingClientRect(), bx = b.left + b.width / 2, by = b.top + b.height / 2;
      let main, cross;
      if (dir === 'down') { if (b.top < a.bottom - 4 && by <= ay + 2) continue; main = by - ay; cross = Math.abs(bx - ax); }
      else if (dir === 'up') { if (b.bottom > a.top + 4 && by >= ay - 2) continue; main = ay - by; cross = Math.abs(bx - ax); }
      else if (dir === 'right' || dir === 'left') {
        // para os lados: só o que está realmente ao lado (não embaixo), e quem está na mesma linha ganha
        if (dir === 'right' ? b.left < a.right - 4 : b.right > a.left + 4) continue;
        main = dir === 'right' ? b.left - a.right + 1 : a.left - b.right + 1;
        const sameRow = b.top < a.bottom - 2 && b.bottom > a.top + 2;
        cross = sameRow ? 0 : Math.abs(by - ay) + 400;
      }
      if (main <= 0) continue;
      const d = main + cross * 2.2;
      if (d < bestD) { bestD = d; best = el; }
    }
    return focusEl(best);
  }
  // listas longas só desenham o que aparece: anda pela lista rolando junto
  function moveInList(cur, dir) {
    if (!cur.classList.contains('row') || !$('#listItems').contains(cur)) return false;
    const { L, ROW, renderList } = window.__app;
    const A = L.filtered, k = A.indexOf(+cur.dataset.i), nk = k + dir;
    if (k < 0 || nk < 0 || nk >= A.length) return nk < 0 ? false : true;
    const list = $('#list'), y = nk * ROW;
    if (y < list.scrollTop) list.scrollTop = y; else if (y + ROW > list.scrollTop + list.clientHeight) list.scrollTop = y + ROW - list.clientHeight;
    lastRow = String(A[nk]);
    renderList();
    const el = $('#listItems').querySelector(`.row[data-i="${A[nk]}"]`);
    if (el) el.focus({ preventScroll: true });
    else requestAnimationFrame(() => { renderList(); const e2 = $('#listItems').querySelector(`.row[data-i="${A[nk]}"]`); if (e2) e2.focus({ preventScroll: true }); });
    return true;
  }
  function moveInGrid(cur, dir) {
    if (!cur.classList.contains('card')) return false;
    const inner = cur.parentElement, scroller = inner.parentElement;
    const k = +cur.dataset.k, top = cur.offsetTop;
    const cols = [...inner.children].filter(c => c.offsetTop === top).length || 1;
    let nk = k;
    if (dir === 'down') nk = k + cols; else if (dir === 'up') nk = k - cols; else if (dir === 'right') nk = k + 1; else nk = k - 1;
    if ((dir === 'left' && k % cols === 0) || nk < 0) return false;            // sai para as categorias / topo
    if (dir === 'right' && k % cols === cols - 1) return true;
    const go = () => { const el = inner.querySelector(`[data-k="${nk}"]`); if (el) { el.focus({ preventScroll: true }); const r = el.getBoundingClientRect(), s = scroller.getBoundingClientRect(); if (r.top < s.top) scroller.scrollTop -= s.top - r.top + 16; else if (r.bottom > s.bottom) scroller.scrollTop += r.bottom - s.bottom + 16; return true; } return false; };
    if (go()) return true;
    const rowH = cur.offsetHeight + 16;
    scroller.scrollTop += dir === 'up' ? -rowH : rowH;
    scroller.dispatchEvent(new Event('scroll'));
    requestAnimationFrame(() => requestAnimationFrame(go));
    return true;
  }

  const DIRS = { ArrowUp: 'up', ArrowDown: 'down', ArrowLeft: 'left', ArrowRight: 'right' };
  window.addEventListener('keydown', e => {
    if (!info.isTV) return;
    const ae = document.activeElement, tag = (ae && ae.tagName || '').toLowerCase();
    const typing = tag === 'input' || tag === 'textarea' || tag === 'select';
    const dir = DIRS[e.key];
    const app = window.__app; if (!app) return;
    const { fsEl, stepLive, armIdle, togglePlay } = app;
    let fs = null; try { fs = fsEl(); } catch (x) {}
    const inVod = shown('#vod') && !shown('#modal');
    // Tela cheia da TV ao vivo: cima/baixo troca de canal, OK mostra as informações
    if (fs && !inVod && !shown('#modal')) {
      if (dir === 'up' || dir === 'down') { e.preventDefault(); e.stopImmediatePropagation(); stepLive(dir === 'up' ? -1 : 1); armIdle(); return; }
      if (e.key === 'Enter') { e.preventDefault(); e.stopImmediatePropagation(); armIdle(); return; }
      if (dir) { e.preventDefault(); e.stopImmediatePropagation(); armIdle(); return; }
    }
    // Filme/episódio: OK pausa, esquerda/direita avançam (quando o foco não está num botão)
    if (inVod && (!ae || ae === document.body || ae === $('#video') || !scope().contains(ae))) {
      if (e.key === 'Enter') { e.preventDefault(); e.stopImmediatePropagation(); togglePlay(); armIdle(); return; }
      if (dir === 'up' || dir === 'down') { e.preventDefault(); e.stopImmediatePropagation(); armIdle(); defaultFocus(); return; }
      return; // esquerda/direita: o próprio app avança/volta 10s
    }
    if (dir) {
      // campo de texto: as setas para os lados andam no texto; no começo/fim do texto, pulam para o campo vizinho
      if (typing && (dir === 'left' || dir === 'right')) {
        let atEdge = true;
        try {
          const v = ae.value || '', st = ae.selectionStart, en = ae.selectionEnd;
          if (st !== null && st !== undefined && tag !== 'select') atEdge = dir === 'right' ? (en >= v.length) : (st <= 0);
        } catch (x) { atEdge = true; }   // campos de URL/e-mail não informam o cursor: pula direto
        if (!atEdge) return;
      }
      e.preventDefault(); e.stopImmediatePropagation();
      // TV ao vivo: regras fixas entre categorias, filtro (Todos/SD/HD/FHD) e canais
      if (ae && app.S.view === 'live' && scope() === document.body) {
        const inRow = ae.classList.contains('row') && $('#listItems').contains(ae);
        const inChip = ae.classList.contains('qchip');
        const qbox = $('#liveQual'), hasQ = qbox && !qbox.classList.contains('hidden');
        const toCat = () => focusEl($('#liveSide .cat.active') || $('#liveSide .cat'));
        if (inRow && dir === 'left') { toCat(); return; }
        if (inRow && dir === 'right') return;
        if (inRow && dir === 'up' && hasQ && app.L.filtered.indexOf(+ae.dataset.i) === 0) { focusEl(qbox.querySelector('.qchip.on') || qbox.querySelector('.qchip')); return; }
        if (inChip && dir === 'up') return;
        if (inChip && dir === 'left' && !ae.previousElementSibling) { toCat(); return; }
        if (inChip && dir === 'right' && !ae.nextElementSibling) return;
        if (inChip && dir === 'down') { const lr = $('#list').getBoundingClientRect(); const r = [...$('#listItems').querySelectorAll('.row')].find(x => x.getBoundingClientRect().top >= lr.top - 2); if (r) r.focus({ preventScroll: true }); return; }
      }
      if (ae && (dir === 'up' || dir === 'down') && moveInList(ae, dir === 'up' ? -1 : 1)) return;
      if (ae && moveInGrid(ae, dir)) return;
      moveSpatial(dir);
      return;
    }
    // segurar OK em cima do canal = favoritar
    if (e.key === 'Enter' && ae && ae.classList && ae.classList.contains('row') && $('#listItems').contains(ae)) {
      e.preventDefault(); e.stopImmediatePropagation();
      if (e.repeat || okHold) return;
      const row = ae;
      okHold = { row, done: false, t: setTimeout(() => { okHold.done = true; try { window.__app.toggleFav(+row.dataset.i); } catch (x) {} }, 650) };
      return;
    }
    if (e.key === 'Enter' && ae && !typing && ae.tagName !== 'BUTTON' && ae.tagName !== 'A' && ae !== document.body) {
      e.preventDefault(); e.stopImmediatePropagation(); ae.click(); return;
    }
  }, true);

  let okHold = null;
  window.addEventListener('keyup', e => {
    if (!info.isTV || e.key !== 'Enter' || !okHold) return;
    e.preventDefault(); e.stopImmediatePropagation();
    const h = okHold; okHold = null; clearTimeout(h.t);
    if (!h.done && document.body.contains(h.row)) h.row.click();   // toque curto = abre o canal
    else if (h.done) { const el = $('#listItems').querySelector(`.row[data-i="${h.row.dataset.i}"]`); if (el) el.focus({ preventScroll: true }); }
  }, true);

  // teclas que o Android manda direto (voltar, play/pause, canal +/-)
  window.__natKey = k => {
    const app = window.__app; if (!app) return;
    const { back, togglePlay, armIdle, stepLive, S } = app;
    try {
      if (k === 'back') { back(); setTimeout(() => { if (info.isTV && (!document.activeElement || document.activeElement === document.body)) defaultFocus(); }, 80); return; }
      if (k === 'playpause') { togglePlay(); armIdle(); return; }
      if (k === 'menu') { if (S.view === 'live' && window.__app.openGuide) window.__app.openGuide(); return; }
      if (k === 'chup' || k === 'chdown') { if (S.view === 'live') stepLive(k === 'chup' ? -1 : 1); return; }
    } catch (e) {}
  };

  window.addEventListener('load', () => {
    // a cada troca de tela, coloca o foco num lugar útil (TV)
    if (info.isTV) {
      window.__onView = () => setTimeout(defaultFocus, 80);
      setTimeout(defaultFocus, 600);
      const mo = new MutationObserver(() => { if (shown('#modal') && !$('#modalBox').contains(document.activeElement)) setTimeout(defaultFocus, 30); });
      mo.observe($('#modal'), { attributes: true, attributeFilter: ['class'] });
      const ma = $('#activate'); if (ma) new MutationObserver(() => { if (shown('#activate')) setTimeout(defaultFocus, 60); }).observe(ma, { attributes: true, attributeFilter: ['class'] });
      document.addEventListener('focusout', () => setTimeout(() => { if (!document.activeElement || document.activeElement === document.body) defaultFocus(); }, 120));
    }
    // janela flutuante no celular
    if (!info.isTV) { const b = $('#pipBtn'); if (b) { b.classList.remove('hidden'); b.addEventListener('click', () => N.pip()); } }
  });
})();
