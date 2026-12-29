/* menu.js — só no checklist que o próprio app monta: botão para a tela da conta (sair, atualizar dados, versão)
   e a limpeza do que já foi enviado. */
(function () {
  var linha = document.querySelector(".tecnico-tag");
  if (!linha || !window.AndroidApp) return;
  linha.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:10px;font-size:12px;";
  var bt = document.createElement("button");
  bt.type = "button";
  bt.textContent = "👤 Conta";
  bt.className = "back-btn show";
  bt.addEventListener("click", function () { AndroidApp.voltarInicio(); });
  linha.appendChild(bt);
})();

/* Rascunho de relatório já gerado (29/12/2026, decisão do Kevin): as fotos só saem do celular quando ele aprova.
     enviado   -> o rascunho vai para o "arquivo" e o checklist fica livre para o próximo (pode haver vários do mesmo tipo esperando)
     aprovado ou descartado -> apagado de vez
     recusado ou com defeito -> volta para "em andamento", com as fotos, para o técnico corrigir e gerar de novo
   Se o técnico mexeu no checklist depois de gerar o PDF, `exportado` some e o rascunho não é tocado: tem coisa nova que não foi enviada.
   Usa CHAVE_RASCUNHO, lerRascunho, temRespostasNaoExportadas, apagarRascunho, fecharVisor e renderizar, da casca (checklists_casca.py
   do gestao-infra), e o banco de fotos do checklist (checklists_templates.py: chave "rascunho|sessão|foto"). */
(function () {
  if (!window.AndroidApp || !AndroidApp.relatorios || typeof CHAVE_RASCUNHO === "undefined") return;
  var DIAS = 45;                       // depois disso o app não recebe mais a resposta daquele relatório
  var apagarDaCasca = apagarRascunho, trabalhando = false;

  function abrir(nome, loja, chave) {
    return new Promise(function (ok, erro) {
      var rq = indexedDB.open(nome, 1);
      rq.onupgradeneeded = function () { var s = rq.result.createObjectStore(loja, { keyPath: chave }); if (loja === "fotos") s.createIndex("t", "t"); };
      rq.onsuccess = function () { ok(rq.result); };
      rq.onerror = function () { erro(rq.error); };
    });
  }
  // Roda fn(loja) numa transação e só termina quando ela estiver gravada
  async function banco(nome, loja, chave, modo, fn) {
    var db = await abrir(nome, loja, chave);
    try {
      return await new Promise(function (ok, erro) {
        var tx = db.transaction(loja, modo), rq = fn(tx.objectStore(loja));
        tx.oncomplete = function () { ok(rq && rq.result); };
        tx.onerror = tx.onabort = function () { erro(tx.error); };
      });
    } finally { db.close(); }
  }
  function fotos(modo, fn) { return banco("chk_rascunho_fotos_v1", "fotos", "k", modo, fn); }
  function arquivo(modo, fn) { return banco("chk_arquivo_v1", "rascunhos", "marca", modo, fn); }
  function faixa(pre) { return IDBKeyRange.bound(pre, pre + "\uffff"); }

  function acabou(x) { return x === "aprovado" || x === "descartado"; }
  function situacoes() {
    var s = {};
    JSON.parse(AndroidApp.relatorios()).forEach(function (r) { if (r.rascunho) s[r.rascunho] = r.situacao; });
    return s;
  }
  function soltarVideos(sessao) {
    if (sessao && AndroidApp.videos) JSON.parse(AndroidApp.videos(sessao)).forEach(function (v) { AndroidApp.removerVideo(v.id); });
  }
  function aberto(doc) { return sessionStorage.getItem("chk_visor_doc") === doc; }

  // Copia o rascunho para o arquivo e só depois apaga o original. Os vídeos continuam ligados a ele.
  async function arquivar(doc, s) {
    var chave = CHAVE_RASCUNHO[doc], sid = sessionStorage.getItem(chave + "__sid") || "", pre = chave + "|" + sid + "|";
    var txt = sessionStorage.getItem(chave);
    var lista = await fotos("readonly", function (l) { return l.getAll(faixa(pre)); });
    await arquivo("readwrite", function (l) {
      l.put({ marca: s.relatorio, doc: doc, txt: txt, t: Date.now(), videos: s.videoSessao || "",
              fotos: lista.map(function (f) { return { id: f.k.slice(pre.length), d: f.d }; }) });
    });
    if (sessionStorage.getItem(chave) === txt) apagarDaCasca(doc);
    else if (!lerRascunho(doc)) await fotos("readwrite", function (l) { l.delete(faixa(pre)); });
    else if (sessionStorage.getItem(chave + "__sid") !== sid) await fotos("readwrite", function (l) { l.delete(faixa(pre)); });
  }

  // Técnico escolheu "começar um novo" com o relatório anterior ainda sem resposta (ex.: na fila, sem sinal): guarda em vez de apagar.
  window.apagarRascunho = function (doc) {
    var s = lerRascunho(doc), sit = null;
    try { sit = s && s.exportado && s.relatorio ? situacoes()[s.relatorio] : null; } catch (e) { /* sem a lista: apaga como antes */ }
    if (!sit || acabou(sit)) { if (s) soltarVideos(s.videoSessao); return apagarDaCasca(doc); }
    arquivar(doc, s).catch(function () {});
    sessionStorage.removeItem(CHAVE_RASCUNHO[doc]);                  // o checklist novo abre já, em branco e com outra sessão
    sessionStorage.removeItem(CHAVE_RASCUNHO[doc] + "__sid");
  };

  function reabrir(doc, s) {                                          // o próprio rascunho ainda está no lugar: só volta a "em andamento"
    delete s.exportado; delete s.relatorio;
    sessionStorage.setItem(CHAVE_RASCUNHO[doc], JSON.stringify(s));
  }
  async function devolver(r) {
    var chave = CHAVE_RASCUNHO[r.doc], sid = Date.now().toString(36) + Math.random().toString(36).slice(2, 8), s = JSON.parse(r.txt);
    await fotos("readwrite", function (l) { r.fotos.forEach(function (f) { l.put({ k: chave + "|" + sid + "|" + f.id, d: f.d, t: Date.now() }); }); });
    if (ocupado(r.doc)) { await fotos("readwrite", function (l) { l.delete(faixa(chave + "|" + sid + "|")); }); return false; }
    sessionStorage.setItem(chave + "__sid", sid);
    s.devolvido = r.marca;                                            // se o app cair aqui, a próxima volta sabe que já devolveu
    reabrir(r.doc, s);
    return true;
  }
  function ocupado(doc) {
    var s = lerRascunho(doc);
    return aberto(doc) || !!s && (!!s.exportado || temRespostasNaoExportadas(doc));
  }

  async function volta() {
    var docs = Object.keys(CHAVE_RASCUNHO), sit = situacoes(), mudou = false;
    for (var doc of docs) {
      var s = lerRascunho(doc), x = s && s.exportado && s.relatorio ? sit[s.relatorio] : null;
      if (!x || x === "fila") continue;
      if (aberto(doc)) {                                              // fecha primeiro, senão ele grava de novo ao sair
        fecharVisor();
        AndroidApp.aviso(x === "recusado" || x === "corrompido" ? "Relatório devolvido: veja o motivo em Conta." : x === "descartado" ? "Relatório descartado pelo Kevin." : "Relatório enviado ✔");
        setTimeout(limpar, 1000);
        continue;
      }
      if (acabou(x)) { soltarVideos(s.videoSessao); apagarDaCasca(doc); }
      else if (x === "recusado" || x === "corrompido") reabrir(doc, s);
      else await arquivar(doc, s);
      mudou = true;
    }
    var marcas = await arquivo("readonly", function (l) { return l.getAllKeys(); });
    for (var marca of marcas) {
      var y = sit[marca];
      if (y && !/^(aprovado|descartado|recusado|corrompido)$/.test(y)) continue;                // ainda sem resposta
      var r = await arquivo("readonly", (function (m) { return function (l) { return l.get(m); }; })(marca)), sai = false;
      if (acabou(y) || !y && Date.now() - r.t > DIAS * 864e5) { soltarVideos(r.videos); sai = true; }
      else if (y) sai = !CHAVE_RASCUNHO[r.doc] || (lerRascunho(r.doc) || {}).devolvido === marca || !ocupado(r.doc) && await devolver(r);
      if (!sai) continue;
      await arquivo("readwrite", (function (m) { return function (l) { l.delete(m); }; })(marca));
      mudou = true;
    }
    if (mudou) renderizar();
  }
  async function limpar() {
    if (trabalhando) return;
    trabalhando = true;
    try { await volta(); } catch (e) { /* tenta de novo na próxima volta */ } finally { trabalhando = false; }
  }
  setTimeout(limpar, 1500);
  setInterval(function () { if (!document.hidden) limpar(); }, 10000);
  document.addEventListener("visibilitychange", function () { if (!document.hidden) limpar(); });
})();
