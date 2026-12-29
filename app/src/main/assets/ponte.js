/*
 * ponte.js — roda ANTES de qualquer script, em toda página e em todo iframe do app (28/12/2026).
 * Faz o checklist (o mesmo HTML do Gestão Infra) funcionar dentro do app:
 *   1. sessionStorage -> localStorage: o rascunho sobrevive se o Android fechar o app no meio da vistoria
 *      (no Chrome a aba guardava o sessionStorage; no app ele sumiria junto com o processo).
 *      As chaves ganham o prefixo "s:": o checklist, ao abrir, apaga do localStorage tudo que se chama
 *      "checklist_..._draft_" (limpeza de rascunhos antigos do Chrome) e apagaria o rascunho em andamento.
 *   2. Download (jsPDF doc.save, links com download=) -> salva o arquivo em Downloads pelo app.
 *   3. navigator.share (enviar o PDF pelo WhatsApp) -> folha de compartilhar do Android.
 * A ponte nativa é o objeto `AndroidApp` (MainActivity.Ponte).
 */
(function () {
  if (window.__ponteApp) return;
  window.__ponteApp = true;

  function app() {
    try { if (window.AndroidApp) return window.AndroidApp; } catch (e) {}
    try { if (window.parent && window.parent.AndroidApp) return window.parent.AndroidApp; } catch (e) {}
    return null;
  }

  // ---------- 1. rascunho persistente ----------
  try {
    var ls = window.localStorage, PRE = "s:";
    var minhas = function () { return Object.keys(ls).filter(function (k) { return k.indexOf(PRE) === 0; }); };
    Object.keys(ls).forEach(function (k) {            // rascunho gravado por versões até a 1.0.8, sem prefixo
      if (/^(checklist_|chk_)/.test(k)) {
        if (ls.getItem(PRE + k) === null) ls.setItem(PRE + k, ls.getItem(k));
        ls.removeItem(k);
      }
    });
    var sessao = {
      getItem: function (k) { return ls.getItem(PRE + k); },
      setItem: function (k, v) { ls.setItem(PRE + k, v); },
      removeItem: function (k) { ls.removeItem(PRE + k); },
      clear: function () { minhas().forEach(function (k) { ls.removeItem(k); }); },
      key: function (i) { var k = minhas()[i]; return k === undefined ? null : k.slice(PRE.length); },
      get length() { return minhas().length; }
    };
    Object.defineProperty(window, "sessionStorage", { configurable: true, get: function () { return sessao; } });
  } catch (e) { /* segue com o sessionStorage normal */ }

  // ---------- utilidades ----------
  function blobParaBase64(blob) {
    return new Promise(function (ok, erro) {
      var r = new FileReader();
      r.onload = function () { var s = String(r.result); ok(s.slice(s.indexOf(",") + 1)); };
      r.onerror = function () { erro(r.error); };
      r.readAsDataURL(blob);
    });
  }
  function urlParaBlob(url) { return fetch(url).then(function (r) { return r.blob(); }); }
  function avisar(msg) { var a = app(); if (a && a.aviso) a.aviso(String(msg)); }

  // ---------- 2. downloads ----------
  function ehDownload(el) {
    return el && el.tagName === "A" && el.hasAttribute("download") && /^(blob:|data:)/.test(el.href || "");
  }
  // Marca o rascunho de onde saiu este PDF: depois do envio, o menu.js apaga esse rascunho (fotos inclusive).
  // `state`, `STORAGE_KEY` e `saveDraft` são do checklist (checklists_templates.py do gestao-infra).
  function marcarRascunho() {
    try {
      if (typeof STORAGE_KEY === "undefined" || !state.exportado) return "";
      state.relatorio = Date.now().toString(36) + Math.random().toString(36).slice(2, 10);
      saveDraft(true);
      return state.relatorio;
    } catch (e) { return ""; }
  }
  function baixar(el) {
    var nome = el.getAttribute("download") || "arquivo", marca = /\.pdf$/i.test(nome) ? marcarRascunho() : "";
    urlParaBlob(el.href).then(function (blob) {
      return blobParaBase64(blob).then(function (b64) {
        var a = app();
        if (!a) throw new Error("ponte do app indisponível");
        if (a.rascunhoDoRelatorio) a.rascunhoDoRelatorio(marca);
        a.salvarArquivo(nome, blob.type || "application/octet-stream", b64);
      });
    }).catch(function (e) { avisar("Não consegui salvar o arquivo: " + e.message); });
  }
  var clickOriginal = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (ehDownload(this)) { baixar(this); return; }
    return clickOriginal.apply(this, arguments);
  };
  var dispatchOriginal = EventTarget.prototype.dispatchEvent;
  EventTarget.prototype.dispatchEvent = function (ev) {
    if (ev && ev.type === "click" && ehDownload(this)) { baixar(this); return true; }
    return dispatchOriginal.apply(this, arguments);
  };
  document.addEventListener("click", function (ev) {           // link de download tocado pelo técnico
    var el = ev.target && ev.target.closest ? ev.target.closest("a[download]") : null;
    if (ehDownload(el)) { ev.preventDefault(); baixar(el); }
  }, true);

  // ---------- 3. compartilhar ----------
  try {
    var compartilhar = function (dados) {
      dados = dados || {};
      var a = app();
      if (!a) return Promise.reject(new DOMException("ponte do app indisponível", "NotAllowedError"));
      var arquivos = dados.files || [];
      if (arquivos.length) {
        var f = arquivos[0];
        return blobParaBase64(f).then(function (b64) {
          a.compartilhar(f.name || "arquivo", f.type || "application/octet-stream", b64, String(dados.text || dados.title || ""));
        });
      }
      a.compartilharTexto(String([dados.title, dados.text, dados.url].filter(Boolean).join("\n")));
      return Promise.resolve();
    };
    Object.defineProperty(navigator, "share", { configurable: true, value: compartilhar });
    Object.defineProperty(navigator, "canShare", { configurable: true, value: function () { return true; } });
  } catch (e) { /* sem compartilhar: o checklist cai no download */ }
})();
