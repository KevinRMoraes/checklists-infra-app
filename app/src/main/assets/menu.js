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

/* Relatório enviado: o rascunho dele, com as fotos, sai do celular (29/12/2026).
   Se o técnico mexeu no checklist depois de gerar o PDF, `exportado` some e o rascunho fica: tem coisa nova que não foi enviada.
   Usa CHAVE_RASCUNHO, lerRascunho, apagarRascunho, fecharVisor e renderizar, da casca (checklists_casca.py do gestao-infra). */
(function () {
  if (!window.AndroidApp || !AndroidApp.relatorios || typeof CHAVE_RASCUNHO === "undefined") return;
  function limpar() {
    try {
      var prontos = Object.keys(CHAVE_RASCUNHO).filter(function (doc) { var s = lerRascunho(doc); return s && s.exportado && s.relatorio; });
      if (!prontos.length) return;
      var enviados = {};
      JSON.parse(AndroidApp.relatorios()).forEach(function (r) {
        if (r.rascunho && r.situacao !== "fila" && r.situacao !== "corrompido") enviados[r.rascunho] = true;
      });
      var mudou = false;
      prontos.forEach(function (doc) {
        var s = lerRascunho(doc);
        if (!enviados[s.relatorio]) return;
        if (sessionStorage.getItem("chk_visor_doc") === doc) {      // está aberto: fecha primeiro, senão ele grava de novo ao sair
          fecharVisor();
          AndroidApp.aviso("Relatório enviado ✔");
          setTimeout(limpar, 1000);
          return;
        }
        if (s.videoSessao && AndroidApp.videos) JSON.parse(AndroidApp.videos(s.videoSessao)).forEach(function (v) { AndroidApp.removerVideo(v.id); });
        apagarRascunho(doc);
        mudou = true;
      });
      if (mudou) renderizar();
    } catch (e) { /* tenta de novo na próxima volta */ }
  }
  setTimeout(limpar, 1500);
  setInterval(function () { if (!document.hidden) limpar(); }, 10000);
  document.addEventListener("visibilitychange", function () { if (!document.hidden) limpar(); });
})();
