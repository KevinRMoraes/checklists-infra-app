# Checklists Unifique (app Android)

App que roda os checklists do Gestão Infra no celular do técnico, com tudo o que o visualizador do WhatsApp bloqueia: câmera, fotos do rascunho, salvar o PDF e enviar pelo WhatsApp.

**Fase 1 (esta versão):** o app abre o **mesmo arquivo .html** que o Gestão Infra já gera. No Gestão Infra nada muda.

---

## Configurar uma vez (no navegador, sem instalar nada)

1. **Repositório:** no GitHub, crie um repositório **privado** (ex.: `checklists-unifique-app`) e envie estes arquivos.
   - Se o GitHub estiver conectado ao Claude, ele sobe os arquivos por você.
   - Manualmente: "Add file" → "Upload files" e arraste todo o conteúdo desta pasta, **incluindo a pasta `.github`**.
2. **Senha da chave:** em Settings → Secrets and variables → Actions → **New repository secret**:
   - Nome: `KEYSTORE_PASSWORD`
   - Valor: uma senha sua, guarde-a.
3. **Gerar a chave (uma vez só):** na aba **Actions**, abra "**1. Gerar chave de assinatura**" e clique em **Run workflow**. Quando terminar, baixe o artefato **chave-assinatura** (um zip).
   - Abra o `KEYSTORE_BASE64.txt`, copie **todo** o texto e crie o segredo `KEYSTORE_BASE64` com esse conteúdo.
   - Guarde o `chave.jks` e a senha num lugar seguro, por exemplo o seu Drive pessoal. **Sem essa chave, nenhuma versão nova instala por cima**: todos teriam de desinstalar e instalar de novo, e o rascunho em andamento se perde.
4. **Gerar o APK:** na aba **Actions**, abra "**2. Gerar APK**" e clique em **Run workflow**. Depois disso, ele roda sozinho a cada alteração.
   - Em poucos minutos, baixe o artefato **checklists-unifique-apk**: é o `checklists-unifique-v1.0.N.apk`.

## Mandar para os técnicos

1. Suba o APK num link (Drive ou OneDrive) e encurte.
2. Mensagem no grupo:
   > 📲 Nova versão do app Checklists Unifique: *link*. Baixe e instale **por cima** (não precisa desinstalar).
3. **Primeira instalação:** o Android pede para "permitir instalar apps desta fonte" (WhatsApp ou Arquivos) e pode mostrar um aviso do Play Protect ("app desconhecido"). Toque em **Instalar assim mesmo**. É normal para app fora da loja.

## Como o técnico usa

1. Você manda o checklist .html pelo WhatsApp, como hoje.
2. No WhatsApp, ele toca no arquivo → **⋮** → **Compartilhar** (ou **Abrir com**) → **Checklists Unifique**. Se a opção não aparecer, ele baixa o arquivo e, no app, toca em **Carregar checklist novo**.
3. Faz a vistoria normalmente. Ao gerar o relatório, o PDF fica em **Downloads › Checklists Unifique** e o app oferece **Enviar** pelo WhatsApp.

## O que muda em relação ao navegador

- **O rascunho não some** se o Android fechar o app no meio da vistoria. Antes, no Chrome, ele sumia ao fechar a aba.
- **O PDF sai sem internet:** o jsPDF vem dentro do app.
- **Voltar do celular:** dentro de um checklist, fecha o checklist (o rascunho fica salvo). Na tela inicial, sai do app.

## Estrutura

| Arquivo | O que faz |
|---|---|
| `app/src/main/java/.../MainActivity.kt` | navegador interno, câmera, seletor de arquivo, GPS, salvar e compartilhar, carregar o checklist |
| `app/src/main/assets/inicio.html` | tela inicial do app |
| `app/src/main/assets/ponte.js` | roda antes do checklist: rascunho persistente, download → Downloads, compartilhar → WhatsApp |
| `app/src/main/java/.../Acesso.kt` | login por técnico: 1º uso, senha pessoal, sessão, limite de tentativas |
| `app/src/main/java/.../Cofre.kt` | criptografia do login (mesmo formato do `app_acessos.py` do gestao-infra) |
| `app/src/main/java/.../Nuvem.kt` | baixa os arquivos do repositório de dados |
| `app/src/main/assets/acessos.json` | lista inicial de logins (só o de teste); depois vale a baixada. Não contém senhas |
| `.github/workflows/gerar-chave.yml` | gera a chave de assinatura (uma vez) |
| `.github/workflows/gerar-apk.yml` | compila e assina o APK a cada alteração |

## Login por técnico (fase 2, item 1 — em teste)

- O login ainda é **opcional**: "Continuar sem login" abre o app como antes. Vira obrigatório quando todos tiverem acesso.
- **1º uso:** o técnico entra com a senha padrão e o app exige que ele crie a dele (6 caracteres ou mais). A senha pessoal nunca sai do celular.
- **Depois:** o app fica logado até tocar em **Sair**. Funciona sem internet.
- **5 senhas erradas** seguidas bloqueiam por 1 minuto.
- **Reset:** no Gestão Infra, Cadastro de Técnicos → Acesso ao app → Resetar senha. O app volta a pedir a senha padrão.
- **Dados do técnico:** ao abrir, o app baixa os dados do repositório público `checklists-infra-dados`, sempre criptografados, e guarda para usar sem sinal. Quem publica é o Gestão Infra (`app_publicacao.py`).
- **Checklist na abertura:** com o técnico logado, o app abre direto nos checklists dele. As perguntas também vêm criptografadas do repositório de dados: mudança em pergunta chega sem versão nova do app. O .html pelo WhatsApp continua funcionando como plano B, na tela **Conta**.
- **Nunca** escreva senhas neste repositório: ele é público.

**Próximos itens da fase 2:** o checklist passa a ficar dentro do app, e o Gestão Infra manda só um arquivo de dados por técnico (`dados_<técnico>.json`).
