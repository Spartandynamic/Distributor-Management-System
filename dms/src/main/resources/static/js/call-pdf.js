/* Table -> PDF download. Pages are drawn with the phone/PC's own fonts, so Tamil remarks print correctly. No library. */
window.callPDF = function (file, title, sub, head, widths, rows) {
  const W = 1684, H = 1190, M = 56, FS = 19, LH = 26, PAD = 9;           // A4 landscape at 144 dpi
  const FONT = '"Plus Jakarta Sans",Poppins,"Noto Sans Tamil","Nirmala UI","Latha",Arial,sans-serif';
  const sum = widths.reduce((a, b) => a + b, 0), ws = widths.map(w => w * (W - 2 * M) / sum), pages = [];
  let cv, c, y;
  const wrap = (t, w) => {
    const out = [];
    String(t == null ? "" : t).split("\n").forEach(par => {
      let l = "";
      par.split(/\s+/).forEach(word => {
        while (c.measureText(word).width > w && word.length > 1) {        // very long word
          let n = word.length; while (n > 1 && c.measureText(word.slice(0, n)).width > w) n--;
          if (l) { out.push(l); l = ""; } out.push(word.slice(0, n)); word = word.slice(n);
        }
        const t2 = l ? l + " " + word : word;
        if (c.measureText(t2).width > w && l) { out.push(l); l = word; } else l = t2;
      });
      out.push(l);
    });
    return out;
  };
  const headRow = () => {
    c.font = "700 17px " + FONT;
    const L = head.map((h, i) => wrap(h, ws[i] - 2 * PAD)), h = Math.max(...L.map(l => l.length)) * 22 + 2 * PAD;
    c.fillStyle = "#14284b"; c.fillRect(M, y, W - 2 * M, h); c.fillStyle = "#fff";
    let x = M; L.forEach((l, i) => { l.forEach((s, k) => c.fillText(s, x + PAD, y + PAD + 16 + k * 22)); x += ws[i]; });
    y += h; c.font = FS + "px " + FONT;
  };
  const page = first => {
    cv = document.createElement("canvas"); cv.width = W; cv.height = H; c = cv.getContext("2d"); pages.push(cv);
    c.fillStyle = "#fff"; c.fillRect(0, 0, W, H); y = M;
    if (first) {
      c.fillStyle = "#14284b"; c.font = "800 34px " + FONT; c.fillText(title, M, y + 28); y += 46;
      c.fillStyle = "#56627a"; c.font = "20px " + FONT; wrap(sub, W - 2 * M).forEach(s => { c.fillText(s, M, y + 18); y += 28; }); y += 12;
    }
    headRow();
  };
  page(true);
  rows.forEach((r, n) => {
    c.font = FS + "px " + FONT;
    let L = r.map((v, i) => wrap(v, ws[i] - 2 * PAD));
    while (L.some(l => l.length)) {
      const room = Math.floor((H - M - 30 - y - 2 * PAD) / LH), need = Math.max(...L.map(l => l.length));
      const full = Math.floor((H - 2 * M - 80) / LH);
      if (room < 1 || (need > room && need <= full)) { page(false); continue; }
      const take = Math.min(need, room), h = take * LH + 2 * PAD;
      if (n % 2) { c.fillStyle = "#f4f7fd"; c.fillRect(M, y, W - 2 * M, h); }
      c.fillStyle = "#1b2430"; let x = M;
      L.forEach((l, i) => { l.slice(0, take).forEach((s, k) => c.fillText(s, x + PAD, y + PAD + 18 + k * LH)); x += ws[i]; });
      y += h; c.fillStyle = "#d9dfeb"; c.fillRect(M, y - 1, W - 2 * M, 1);
      L = L.map(l => l.slice(take));
    }
  });
  const gen = "Generated " + new Date().toLocaleString("en-IN");
  pages.forEach((p, i) => { const g = p.getContext("2d"); g.fillStyle = "#6b7686"; g.font = "16px " + FONT; g.fillText(gen + "  ·  Page " + (i + 1) + " of " + pages.length, M, H - 26); });

  const enc = s => { const b = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) b[i] = s.charCodeAt(i) & 255; return b; };
  const parts = [], off = []; let len = 0;
  const put = b => { if (typeof b === "string") b = enc(b); parts.push(b); len += b.length; };
  const obj = (n, a, bin, z) => { off[n] = len; put(n + " 0 obj\n"); put(a); if (bin) put(bin); if (z) put(z); put("\nendobj\n"); };
  put("%PDF-1.4\n%\xe2\xe3\xcf\xd3\n");
  obj(1, "<< /Type /Catalog /Pages 2 0 R >>");
  obj(2, "<< /Type /Pages /Count " + pages.length + " /Kids [" + pages.map((_, i) => (3 + i * 3) + " 0 R").join(" ") + "] >>");
  pages.forEach((p, i) => {
    const n = 3 + i * 3, jpg = enc(atob(p.toDataURL("image/jpeg", .88).split(",")[1])), dr = "q 842 0 0 595 0 0 cm /I Do Q";
    obj(n, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 842 595] /Resources << /XObject << /I " + (n + 1) + " 0 R >> >> /Contents " + (n + 2) + " 0 R >>");
    obj(n + 1, "<< /Type /XObject /Subtype /Image /Width " + W + " /Height " + H + " /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length " + jpg.length + " >>\nstream\n", jpg, "\nendstream");
    obj(n + 2, "<< /Length " + dr.length + " >>\nstream\n" + dr + "\nendstream");
  });
  const x = len, N = 3 + pages.length * 3;
  put("xref\n0 " + N + "\n0000000000 65535 f \n" + off.slice(1).map(o => String(o).padStart(10, "0") + " 00000 n \n").join("") + "trailer\n<< /Size " + N + " /Root 1 0 R >>\nstartxref\n" + x + "\n%%EOF");
  const a = document.createElement("a"); a.href = URL.createObjectURL(new Blob(parts, { type: "application/pdf" })); a.download = file + ".pdf";
  document.body.appendChild(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 60000);
  return pages.length;
};
