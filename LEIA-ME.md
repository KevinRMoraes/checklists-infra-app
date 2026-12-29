# Checklists Unifique (app Android)

App que roda os checklists do Gestão Infra no celular do técnico, com tudo o que o visualizador do WhatsApp bloqueia: câmera, fotos do rascunho, salvar o PDF e enviar pelo WhatsApp.

O técnico entra com o login dele e o app abre direto nos checklists, com os POPs dele. Tudo vem do Gestão Infra pelo repositório `checklists-infra-dados`, criptografado.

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

1. No Gestão Infra, em **Cadastro de Técnicos › Acesso ao app**, gere o acesso e toque em **Copiar mensagem para o técnico**: ela leva o link do APK mais recente, o login e a senha.
2. Depois de instalado, o app confere a versão sozinho ao abrir e avisa quando há uma nova.
3. **Primeira instalação:** o Android pede para "permitir instalar apps desta fonte" (WhatsApp ou Arquivos) e pode mostrar um aviso do Play Protect ("app desconhecido"). Toque em **Instalar assim mesmo**. É normal para app fora da loja.

## Como o técnico usa

1. Entra com o login e a senha padrão, e cria a senha dele.
2. O app abre nos checklists. Ele faz a vistoria normalmente, com ou sem internet.
3. Ao gerar o relatório, o PDF fica em **Downloads › Checklists Unifique** até ser enviado e o app oferece **Enviar**.

## O que muda em relação ao navegador

- **O rascunho não some** se o Android fechar o app no meio da vistoria. Antes, no Chrome, ele sumia ao fechar a aba.
- **O PDF sai sem internet:** o jsPDF vem dentro do app.
- **Voltar do celular:** dentro de um checklist, fecha o checklist (o rascunho fica salvo). Na tela inicial, sai do app.

## Estrutura

| Arquivo | O que faz |
|---|---|
| `app/src/main/java/.../MainActivity.kt` | navegador interno, câmera, seletor de arquivo, GPS, salvar e compartilhar |
| `app/src/main/assets/inicio.html` | tela inicial do app |
| `app/src/main/assets/ponte.js` | roda antes do checklist: rascunho persistente, download → Downloads, compartilhar → WhatsApp |
| `app/src/main/java/.../Acesso.kt` | login por técnico: 1º uso, senha pessoal, sessão, limite de tentativas |
| `app/src/main/java/.../Cofre.kt` | criptografia do login (mesmo formato do `app_acessos.py` do gestao-infra) |
| `app/src/main/java/.../Nuvem.kt` | baixa os arquivos do repositório de dados |
| `app/src/main/java/.../Envio.kt` e `EnvioWorker.kt` | fila de relatórios e envio em segundo plano (mesmo formato do `app_entrada.py`) |
| `app/src/main/java/.../Videos.kt` e `Preparador.kt` | vídeos dos checklists: guarda, redução para 720p e envio em partes (mesmo formato do `app_videos.py`) |
| `app/src/main/java/.../Gestor.kt` e `Paginas.kt` | tela do gestor: lista de relatórios, PDF em imagens e decisões (mesmo formato do `app_gestor.py`) |
| `app/src/main/assets/acessos.json` | lista inicial de logins (só o de teste); depois vale a baixada. Não contém senhas |
| `.github/workflows/gerar-chave.yml` | gera a chave de assinatura (uma vez) |
| `.github/workflows/gerar-apk.yml` | compila e assina o APK a cada alteração |

## Login por técnico (fase 2)

- O login é **obrigatório** desde a 1.0.10.
- **1º uso:** o técnico entra com a senha padrão e o app exige que ele crie a dele (6 caracteres ou mais). A senha pessoal nunca sai do celular.
- **Depois:** o app fica logado até tocar em **Sair**. Funciona sem internet.
- **5 senhas erradas** seguidas bloqueiam por 1 minuto.
- **Reset:** no Gestão Infra, Cadastro de Técnicos → Acesso ao app → Resetar senha. O app volta a pedir a senha padrão.
- **Dados do técnico:** ao abrir, o app baixa os dados do repositório público `checklists-infra-dados`, sempre criptografados, e guarda para usar sem sinal. Quem publica é o Gestão Infra (`app_publicacao.py`).
- **Checklist na abertura:** com o técnico logado, o app abre direto nos checklists dele. As perguntas também vêm criptografadas do repositório de dados: mudança em pergunta chega sem versão nova do app. O .html pelo WhatsApp deixou de ser aceito na 1.0.10.
- **Nunca** escreva senhas neste repositório: ele é público.

## Aprovar pelo celular (gestor)

- O login **gestor** é criado no Gestão Infra, em **Técnicos e app › Aprovar pelo celular**. Com ele o app não mostra checklists: mostra os relatórios que esperam aprovação, abre o PDF e manda **Aprovar** ou **Recusar**.
- Quem importa é o Gestão Infra, no PC, em até 5 minutos e quando ele estiver ligado. A decisão tomada sem internet sai sozinha depois.
- A lista, os PDFs e as decisões passam pelo repositório privado `checklists-infra-entrada`, cifrados com a chave desse login. O PDF não fica gravado no celular: some ao fechar.
- **Bloquear acesso**, na mesma tela do PC, tira o login do ar e apaga o que estava no caminho. O app sai sozinho na próxima vez que tiver internet.
- A página vem do Gestão Infra (`app_gestor.html`): mudar a tela não pede versão nova do app.

## Envio dos relatórios

- **Nada fica no celular do técnico:** com o envio concluído saem o PDF de Downloads, as fotos originais da câmera e os vídeos. O rascunho com as fotos espera guardado dentro do app: aprovado, é apagado; recusado, volta para "em andamento" para corrigir (`menu.js`). Sem resposta em 45 dias, também é apagado.
- Ao gerar o PDF, o app guarda uma cópia em Downloads e põe o relatório numa fila, criptografado de modo que só o Gestão Infra abre.
- A fila sai sozinha no **Wi-Fi**, mesmo com o app fechado, ou na hora com **Enviar agora**. Se a conexão cair, continua de onde parou.
- **Vídeos**: até 1 minuto cada e 5 por relatório, gravados pela câmera do celular (sem permissão extra). Saem depois do relatório, **só no Wi-Fi**; não entram no PDF.
- A situação aparece em **Conta › Enviados recentemente**: na fila, enviado, recebido, aprovado ou recusado (com o motivo).
- O destino é o repositório privado `checklists-infra-entrada`. O endereço e o token chegam ao app dentro dos dados criptografados do técnico; **nunca** ficam aqui.
- Enquanto o Gestão Infra não publicar o token, o app oferece o WhatsApp, como antes.
