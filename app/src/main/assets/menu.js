/* menu.js — só no checklist que o próprio app monta: botão para a tela da conta (sair, atualizar dados, versão). */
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
