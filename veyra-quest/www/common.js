// Utilidades compartidas: señalización por sondeo corto contra server.ps1
export const $ = (s, r = document) => r.querySelector(s);
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
export const clamp = (v, a, b) => Math.min(b, Math.max(a, v));

export const store = {
  get(k, d) {
    try { const v = localStorage.getItem(k); return v == null ? d : JSON.parse(v); } catch { return d; }
  },
  set(k, v) {
    try { localStorage.setItem(k, JSON.stringify(v)); } catch { /* sin almacenamiento */ }
  },
};

export class Signal {
  constructor(id) {
    this.id = id;
    this.onmessage = null;
    this.onstatus = null;
    this.online = false;
    this.alive = true;
    this._q = Promise.resolve();
    this._loop();
  }

  // Los envíos se serializan para que offer/answer lleguen antes que sus candidatos
  send(to, type, data) {
    const body = JSON.stringify({ from: this.id, to, type, data });
    this._q = this._q.then(async () => {
      for (let i = 0; i < 3; i++) {
        try {
          const r = await fetch('/api/send', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body });
          if (r.ok) return;
        } catch { /* reintento */ }
        await sleep(300);
      }
    });
    return this._q;
  }

  _setOnline(v) {
    if (v !== this.online) { this.online = v; this.onstatus?.(v); }
  }

  async _loop() {
    while (this.alive) {
      let n = 0;
      try {
        const r = await fetch('/api/poll?id=' + encodeURIComponent(this.id), { cache: 'no-store' });
        if (!r.ok) throw new Error(r.status);
        const msgs = await r.json();
        this._setOnline(true);
        n = msgs.length;
        for (const m of msgs) {
          try { await this.onmessage?.(m); } catch (e) { console.error('señalización', e); }
        }
      } catch {
        this._setOnline(false);
        await sleep(1500);
      }
      await sleep(n ? 20 : 250);
    }
  }
}

export function fmtMbps(bps) {
  return bps == null || !isFinite(bps) ? '–' : (bps / 1e6).toFixed(1) + ' Mbps';
}
