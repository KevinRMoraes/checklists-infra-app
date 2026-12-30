package br.com.unifique.checklists

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.util.Base64
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Checklists Unifique.
 *
 * Abre os checklists do técnico logado (baixados e descriptografados por Acesso.kt, montados por Montador.kt) num
 * navegador interno, com câmera, fotos do rascunho (IndexedDB, que exige "contexto seguro"), PDF e compartilhar.
 *
 * As páginas são servidas em https://appassets.androidplatform.net/: é um endereço https "de mentira", só dentro do
 * app, mas conta como contexto seguro — sem internet, sem servidor.
 *   /app/...                    -> arquivos do próprio app (inicio.html, ponte.js, menu.js)
 *   /dados/meu-checklist.html   -> checklists do técnico, montados na hora (ou a tela do gestor)
 *   /relatorio/<id>/<n>.jpg     -> página do PDF que o gestor está vendo (Paginas.kt)
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val URL_INICIO = "https://$HOST/app/inicio.html"
        private const val URL_CONTA = "$URL_INICIO?conta=1"        // tela inicial sem pular para o checklist
        private const val URL_MEU = "https://$HOST/dados/meu-checklist.html"   // montado na hora, nunca gravado aberto
        private val PAGINA_DO_RELATORIO = Regex("/relatorio/([0-9a-f]{16})/(\\d{1,4})\\.jpg")
        private const val INTERVALO_SINCRONIA_MS = 10 * 60_000L
        private const val ESTADO_URI_FOTO = "uri_foto"
        private const val INTERVALO_VERSAO_MS = 10 * 60_000L
        private const val URL_JSPDF_CDN = "https://cdnjs.cloudflare.com/ajax/libs/jspdf/2.5.1/jspdf.umd.min.js"
    }

    private lateinit var web: WebView
    private var callbackArquivo: ValueCallback<Array<Uri>>? = null
    private var uriFoto: Uri? = null
    private var geoPendente: Pair<String, GeolocationPermissions.Callback>? = null

    private var atualizacao: Atualizacao? = null           // versão nova encontrada no GitHub (ou null)
    private var baixandoAtualizacao = false
    private val conferindoVersao = AtomicBoolean(false)
    private var ultimaConferencia = 0L
    private var ultimaPerguntada = 0L                      // versão que o técnico já viu e deixou para depois
    @Volatile private var estadoVersao = "{\"situacao\":\"conferindo\",\"nova\":\"\"}"

    private val acesso by lazy { Acesso(applicationContext) }      // login por técnico (fase 2)
    private val conferindoSenha = AtomicBoolean(false)
    private val sincronizando = AtomicBoolean(false)
    private var ultimaSincronia = 0L
    private var relatorioAberto: Pair<String, Paginas>? = null       // só o gestor
    private val pedidoDeRelatorio = AtomicInteger()        // fechou ou abriu outro enquanto baixava: o que chegar atrasado é descartado
    @Volatile private var rascunhoDoPdf = ""
    @Volatile private var videosDoRelatorio = "[]"         // vídeos do PDF que está para ser salvo

    data class Atualizacao(val codigo: Long, val nome: String, val urlApk: String, val notas: String)

    private val carregador by lazy {
        WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/app/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }

    // ---------- resultados de outras telas (câmera, seletor de arquivo, permissão de GPS) ----------
    private val tirarFoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        entregarArquivo(if (ok) uriFoto else null)
    }
    private val escolherArquivo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        entregarArquivo(uri)
    }
    /** Câmera do celular em modo vídeo, já com o limite de 1 minuto. */
    private val gravarVideo = registerForActivityResult(object : ActivityResultContracts.CaptureVideo() {
        override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input)
            .putExtra(MediaStore.EXTRA_DURATION_LIMIT, Videos.MAXIMO_SEGUNDOS)
            .putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1)
    }) { ok -> videoGravado(ok) }
    /** Ditado (30/12/2026): o reconhecimento de voz do Android escreve a descrição da atividade. Responde por window.respostaVoz. */
    private val ouvirVoz = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val texto = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        web.evaluateJavascript("window.respostaVoz && respostaVoz(${JSONObject().put("texto", texto)})", null)
    }
    private val pedirAvisos = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* sem resposta: só não avisa */ }
    private val pedirGps = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        val ok = r.values.any { it }
        geoPendente?.let { (origem, cb) -> cb.invoke(origem, ok, false) }
        geoPendente = null
    }

    private fun entregarArquivo(uri: Uri?) {
        callbackArquivo?.onReceiveValue(uri?.let { arrayOf(it) })
        callbackArquivo = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uriFoto = savedInstanceState?.getString(ESTADO_URI_FOTO)?.let(Uri::parse)
        // Aviso de atividade nova (30/12/2026): confere a agenda a cada 15 min com o app fechado; no Android 13+ pede a permissão uma vez.
        Avisos.agendar(applicationContext)
        if (android.os.Build.VERSION.SDK_INT >= 33 && savedInstanceState == null &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            pedirAvisos.launch(Manifest.permission.POST_NOTIFICATIONS)

        web = WebView(this)
        // Android 15+ desenha o app por baixo da barra de status e da barra de navegação (gestos/botões): o botão
        // "Gerar relatório" ficava embaixo dos botões do celular (S26). A moldura recebe o espaço das barras como
        // margem interna, e a página fica só na área livre (o teclado também empurra a página para cima).
        val moldura = FrameLayout(this).apply { setBackgroundColor(0xFF212492.toInt()) }   // roxo Unifique atrás das barras
        moldura.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(moldura)
        ViewCompat.setOnApplyWindowInsetsListener(moldura) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        WindowCompat.getInsetsController(window, moldura).apply {
            isAppearanceLightStatusBars = false        // ícones claros sobre o roxo
            isAppearanceLightNavigationBars = false
        }

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true          // localStorage / sessionStorage
            databaseEnabled = true
            allowFileAccess = false           // nada de file:// — tudo passa pelo carregador https
            allowContentAccess = true         // ler as fotos devolvidas pela câmera (content://)
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(true)
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true
            useWideViewPort = true
        }

        web.addJavascriptInterface(Ponte(), "AndroidApp")

        // ponte.js roda antes de qualquer script, em toda página e iframe (o menu abre cada checklist num iframe)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val script = assets.open("ponte.js").bufferedReader().use { it.readText() }
            WebViewCompat.addDocumentStartJavaScript(web, script, setOf("https://$HOST"))
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // jsPDF vem junto no app: o PDF sai mesmo sem internet no POP (antes vinha do cdnjs na hora)
                if (request.url.toString() == URL_JSPDF_CDN) {
                    try {
                        return WebResourceResponse("application/javascript", "utf-8", assets.open("libs/jspdf.umd.min.js"))
                    } catch (e: Exception) { /* sem a cópia local: busca na internet como antes */ }
                }
                if (request.url.toString() == URL_MEU) return meuChecklist()
                PAGINA_DO_RELATORIO.matchEntire(request.url.path ?: "")?.takeIf { request.url.host == HOST }
                    ?.let { return paginaDoRelatorio(it.groupValues[1], it.groupValues[2].toInt()) }
                return carregador.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == HOST) return false
                // Links externos (Google Maps etc.) abrem fora do app
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, url)); true
                } catch (e: Exception) { true }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                callbackArquivo?.onReceiveValue(null)      // um seletor por vez
                callbackArquivo = callback
                val tipos = params.acceptTypes.filter { it.isNotBlank() }
                val soImagem = tipos.isNotEmpty() && tipos.all { it.startsWith("image/") }
                return try {
                    if (params.isCaptureEnabled || soImagem) abrirCamera() else abrirSeletor(tipos)
                    true
                } catch (e: Exception) {
                    callbackArquivo = null
                    aviso("Não consegui abrir a câmera: ${e.message}")
                    false
                }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                val temPermissao = ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
                if (temPermissao) {
                    callback.invoke(origin, true, false)
                } else {
                    geoPendente = origin to callback
                    pedirGps.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Dentro do menu de checklists: o "voltar" do celular fecha o checklist aberto (igual ao "← voltar"
                // da tela). O rascunho fica salvo.
                val js = "(function(){var o=document.getElementById('visorOverlay');" +
                    "if(o&&o.classList.contains('ativo')&&typeof fecharVisor==='function'){fecharVisor();return 1;}" +
                    "try{if(pilha.length>1){voltar();return 1;}}catch(e){}return 0;})()"
                web.evaluateJavascript(js) { r ->
                    if (r == "1") return@evaluateJavascript
                    when {
                        web.url == URL_MEU -> web.loadUrl(URL_CONTA)
                        else -> finish()
                    }
                }
            }
        })

        if (savedInstanceState == null) conferirAtualizacao(Motivo.ABERTURA)       // antes de carregar qualquer tela
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        if (web.url == null) web.loadUrl(URL_INICIO)
        Thread { try { acesso.videos.limpar(); acesso.limparEnviados(); Limpeza.passagem(applicationContext) } catch (e: Exception) { } }.start()
        prepararVideos()                                   // o que ficou pela metade quando o app foi fechado
        File(filesDir, "publico").deleteRecursively()      // .html que vinha pelo WhatsApp (até a 1.0.9)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        uriFoto?.let { outState.putString(ESTADO_URI_FOTO, it.toString()) }
        web.saveState(outState)
    }

    override fun onStop() {
        super.onStop()
        Limpeza.passagem(applicationContext)
    }

    override fun onDestroy() {
        fecharRelatorio()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // o Android costuma manter o app aberto por dias: só conferir "ao abrir" deixava passar versão nova
        if (System.currentTimeMillis() - ultimaConferencia > INTERVALO_VERSAO_MS) conferirAtualizacao(Motivo.VOLTA)
        // app que ficou dias aberto em segundo plano também recebe POP novo
        if (System.currentTimeMillis() - ultimaSincronia > INTERVALO_SINCRONIA_MS && web.url == URL_MEU) sincronizar()
    }

    // ---------- atualização automática ----------
    private fun codigoVersaoAtual(): Long = try {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    } catch (e: Exception) { 0L }

    private enum class Motivo { ABERTURA, VOLTA, BOTAO }

    /**
     * Confere se há versão nova. É a primeira coisa ao abrir o app, e de novo quando ele volta do segundo plano.
     * Versão nova: pergunta se quer atualizar. Em dia: diz "App atualizado". Sem internet: a tela da Conta mostra.
     */
    private fun conferirAtualizacao(motivo: Motivo) {
        if (!conferindoVersao.compareAndSet(false, true)) {
            if (motivo == Motivo.BOTAO) aviso("Conferindo…")
            return
        }
        ultimaConferencia = System.currentTimeMillis()
        mostrarEstadoVersao("conferindo")
        Thread {
            val ultima = try { Versoes.ultima() } catch (e: Exception) { null }
            val nova = ultima?.takeIf { it.codigo > codigoVersaoAtual() }
                ?.let { Atualizacao(it.codigo, it.nome, it.urlApk, Versoes.notas(it.nome)) }
            conferindoVersao.set(false)
            runOnUiThread {
                if (ultima == null) {
                    ultimaConferencia = 0L                       // tenta de novo na próxima vez que o app voltar à tela
                    mostrarEstadoVersao(if (atualizacao != null) "nova" else "falhou")
                    if (motivo == Motivo.BOTAO) aviso("Não consegui conferir. Verifique a internet e tente de novo.")
                    return@runOnUiThread
                }
                atualizacao = nova
                mostrarEstadoVersao(if (nova != null) "nova" else "atualizado")
                when {
                    nova == null -> if (motivo != Motivo.VOLTA) aviso("App atualizado ✔")
                    motivo != Motivo.VOLTA -> perguntarAtualizacao(nova)
                    nova.codigo != ultimaPerguntada -> seNaoEstiverPreenchendo { perguntarAtualizacao(nova) }
                }
            }
        }.start()
    }

    /** A tela inicial também lê este estado ao carregar (Ponte.estadoVersao): a resposta pode chegar antes dela. */
    private fun mostrarEstadoVersao(situacao: String) {
        estadoVersao = JSONObject().put("situacao", situacao).put("nova", atualizacao?.nome ?: "").toString()
        web.evaluateJavascript("window.mostrarAtualizacao && mostrarAtualizacao($estadoVersao)", null)
    }

    /** No meio de um checklist, não interrompe: pergunta na próxima vez. */
    private fun seNaoEstiverPreenchendo(acao: () -> Unit) {
        web.evaluateJavascript("document.getElementById('visorOverlay')?.classList.contains('ativo') ? 1 : 0") { r ->
            if (r != "1") acao()
        }
    }

    private fun perguntarAtualizacao(nova: Atualizacao) {
        if (isFinishing) return
        ultimaPerguntada = nova.codigo
        AlertDialog.Builder(this)
            .setTitle("Nova versão disponível")
            .setMessage("Versão ${nova.nome} do app (você está na ${Ponte().versao()}).\n\n" +
                (if (nova.notas.isNotBlank()) "O que mudou: ${nova.notas}\n\n" else "") +
                "O rascunho continua depois de atualizar.")
            .setPositiveButton("Atualizar agora") { _, _ -> baixarEInstalar(nova) }
            .setNegativeButton("Depois", null)
            .show()
    }

    private fun baixarEInstalar(nova: Atualizacao) {
        // Na 1ª vez o Android pede para permitir que este app instale atualizações
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Permitir atualização")
                .setMessage("Na próxima tela, ligue \"Permitir desta fonte\" para o Checklists Unifique e volte aqui. Depois toque em Atualizar de novo.")
                .setPositiveButton("Abrir configuração") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        if (baixandoAtualizacao) return
        baixandoAtualizacao = true
        aviso("Baixando a versão ${nova.nome}…")
        Thread {
            val resultado = try {
                val pasta = File(cacheDir, "atualizacao").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val destino = File(pasta, "checklists-unifique-${nova.nome}.apk")
                val con = (URL(nova.urlApk).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000; readTimeout = 60000; instanceFollowRedirects = true
                }
                con.inputStream.use { entrada -> destino.outputStream().use { entrada.copyTo(it) } }
                con.disconnect()
                if (destino.length() < 100_000) throw IllegalStateException("arquivo incompleto")
                destino
            } catch (e: Exception) { e }
            runOnUiThread {
                baixandoAtualizacao = false
                if (resultado is File) {
                    val uri = FileProvider.getUriForFile(this, "$packageName.arquivos", resultado)
                    startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } else {
                    aviso("Não consegui baixar a atualização (${(resultado as Exception).message}). Tente de novo com internet boa.")
                }
            }
        }.start()
    }

    // ---------- checklist do técnico (fase 2) ----------
    /** Chamado fora da thread da tela, pelo navegador interno. */
    private fun meuChecklist(): WebResourceResponse {
        val pagina = try {
            acesso.meuChecklist()
        } catch (e: Exception) {
            "<!DOCTYPE html><meta charset=\"utf-8\"><script>AndroidApp.aviso('Não consegui montar o checklist. Toque em Atualizar dados.');" +
                "location.replace('$URL_CONTA');</script>"
        }
        return WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
            pagina.byteInputStream(Charsets.UTF_8))
    }

    // ---------- gestor: aprovar pelo celular (Gestor.kt; a página vem do Gestão Infra, app_gestor.html) ----------
    /** Roda fora da thread da tela e responde à página por window.<funcao>. */
    private fun responder(funcao: String, tarefa: () -> JSONObject) {
        Thread {
            val resposta = tarefa()
            runOnUiThread { web.evaluateJavascript("window.$funcao && $funcao($resposta)", null) }
        }.start()
    }

    private fun abrirRelatorio(id: String): JSONObject {
        val pedido = fecharRelatorio()
        val r = JSONObject().put("id", id)
        return try {
            val pdf = acesso.relatorioDoGestor(id) ?: return r.put("erro", "Este relatório não está mais esperando aprovação.")
            val paginas = Paginas.abrir(applicationContext, pdf)
            synchronized(pedidoDeRelatorio) {
                if (pedidoDeRelatorio.get() == pedido) relatorioAberto = id to paginas else paginas.close()
            }
            r.put("paginas", paginas.total)
        } catch (e: IOException) {
            r.put("erro", "Não consegui baixar o relatório. Verifique a internet e tente de novo.")
        } catch (e: Throwable) {                 // inclui falta de memória com PDF muito grande
            r.put("erro", "Não consegui abrir o relatório neste celular (${e.javaClass.simpleName}). Veja no PC.")
        }
    }

    private fun fecharRelatorio(): Int = synchronized(pedidoDeRelatorio) {
        relatorioAberto?.second?.close()
        relatorioAberto = null
        pedidoDeRelatorio.incrementAndGet()
    }

    /** Chamado fora da thread da tela, pelo navegador interno. */
    private fun paginaDoRelatorio(id: String, n: Int): WebResourceResponse {
        val paginas = synchronized(pedidoDeRelatorio) { relatorioAberto?.takeIf { it.first == id }?.second }
        val imagem = try { paginas?.imagem(n) } catch (e: Throwable) { null }
            ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArray(0).inputStream())
        return WebResourceResponse("image/jpeg", null, 200, "OK", mapOf("Cache-Control" to "no-store"), imagem.inputStream())
    }

    private fun sincronizar() {
        if (!sincronizando.compareAndSet(false, true)) return
        ultimaSincronia = System.currentTimeMillis()
        Thread {
            val r = try { acesso.sincronizar() } catch (e: Exception) { JSONObject().put("situacao", "erro_dados") }
            sincronizando.set(false)
            runOnUiThread { aoSincronizar(r) }
        }.start()
    }

    private fun aoSincronizar(r: JSONObject) {
        if (r.optString("situacao") == "ok") Thread { try { Avisos.conferir(applicationContext) } catch (e: Exception) { } }.start()
        if (r.optString("situacao") == "ok" && acesso.temNaFila()) EnvioWorker.agendar(applicationContext, agora = false)
        if (r.optString("situacao") == "ok" && acesso.temVideoNaFila()) VideoWorker.agendar(applicationContext)
        if (web.url != URL_MEU) {
            web.evaluateJavascript("window.respostaSincronia && respostaSincronia($r)", null)
            return
        }
        val semLogin = r.optString("situacao") == "sem_login"
        if (!semLogin && !r.optBoolean("mudou")) return
        // Dados novos com o menu aberto: recarrega. No meio de um checklist, nunca: fica para a próxima abertura.
        web.evaluateJavascript("document.getElementById('visorOverlay')?.classList.contains('ativo') ? 1 : 0") { preenchendo ->
            if (preenchendo != "0" || web.url != URL_MEU) return@evaluateJavascript
            if (semLogin) web.loadUrl(URL_INICIO) else { aviso("Seus dados foram atualizados ✔"); web.reload() }
        }
    }

    /** Guarda a cópia em Downloads e põe na fila do GitHub. false = não deu; segue pelo caminho antigo. */
    private fun entregarRelatorio(nome: String, pdf: ByteArray): Boolean {
        val nVideos: Int
        try {
            val copia = salvarEmDownloads(nome, "application/pdf", pdf)?.toString() ?: ""
            nVideos = acesso.enfileirar(pdf, nome, copia, JSONArray(videosDoRelatorio), rascunhoDoPdf)
            rascunhoDoPdf = ""
            videosDoRelatorio = "[]"
        } catch (e: Throwable) {                 // inclui falta de memória com PDF muito grande
            return false
        }
        EnvioWorker.agendar(applicationContext, agora = false)
        if (nVideos > 0) VideoWorker.agendar(applicationContext)
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            AlertDialog.Builder(this)
                .setTitle("Relatório pronto ✔")
                .setMessage("\"$nome\" está na fila e vai sozinho quando o celular estiver no Wi-Fi.\n\n" +
                    "Quer enviar agora, usando os dados móveis se precisar?\n\n" +
                    (if (nVideos > 0) "🎥 ${if (nVideos == 1) "O vídeo vai" else "Os $nVideos vídeos vão"} em seguida, só no Wi-Fi.\n\n" else "") +
                    "O PDF sai do celular depois do envio, e as fotos depois da aprovação. Acompanhe em Conta › Enviados recentemente.")
                .setPositiveButton("Enviar agora") { _, _ -> EnvioWorker.agendar(applicationContext, agora = true) }
                .setNegativeButton("Esperar o Wi-Fi", null)
                .show()
        }
        return true
    }

    // ---------- câmera e seletor de arquivo ----------
    private fun abrirCamera() {
        val pasta = File(cacheDir, "fotos").apply { mkdirs() }
        val arquivo = File(pasta, "foto_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.arquivos", arquivo)
        uriFoto = uri
        tirarFoto.launch(uri)
    }

    // ---------- vídeo ----------
    private fun abrirCameraDeVideo(rascunho: String, chave: String) {
        val id = acesso.novoVideo(rascunho, chave)
            ?: return aviso("Este relatório já tem ${Videos.MAXIMO_POR_RELATORIO} vídeos, o máximo permitido.")
        try {
            gravarVideo.launch(FileProvider.getUriForFile(this, "$packageName.arquivos", acesso.videos.bruto(id)))
        } catch (e: Exception) {
            acesso.videos.remover(id)
            aviso("Não consegui abrir a câmera de vídeo: ${e.message}")
        }
    }

    /** Volta da câmera. O Android pode ter fechado e reaberto o app nesse meio-tempo: o vídeo da vez está guardado em disco. */
    private fun videoGravado(ok: Boolean) {
        val id = acesso.videos.gravando() ?: return
        val bruto = acesso.videos.bruto(id)
        if (!ok || bruto.length() == 0L) return acesso.videos.remover(id)
        val segundos = Preparador.segundos(bruto)
        if (segundos > Videos.MAXIMO_SEGUNDOS + 1) aviso("O vídeo passou de 1 minuto: só o primeiro minuto será enviado.")
        acesso.videos.gravou(id, segundos.coerceIn(1, Videos.MAXIMO_SEGUNDOS))
        prepararVideos()
    }

    private fun prepararVideos() = Preparador.continuar(applicationContext, acesso.videos) {
        if (acesso.temVideoNaFila()) VideoWorker.agendar(applicationContext)
    }

    private fun abrirSeletor(tipos: List<String>) {
        val mimes = tipos.filter { it.contains("/") }.ifEmpty { listOf("*/*") }.toMutableList()
        if (tipos.any { it.startsWith(".") } && "*/*" !in mimes) mimes.add("*/*")   // ex.: accept=".json"
        escolherArquivo.launch(mimes.toTypedArray())
    }

    // ---------- salvar e compartilhar ----------
    private fun nomeSeguro(nome: String): String =
        nome.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(150).ifBlank { "arquivo" }

    private fun salvarEmDownloads(nome: String, mime: String, dados: ByteArray): Uri? {
        val valores = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, nomeSeguro(nome))
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Checklists Unifique")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, valores) ?: return null
        contentResolver.openOutputStream(uri)?.use { it.write(dados) }
        return uri
    }

    private fun compartilharArquivo(nome: String, mime: String, dados: ByteArray, texto: String) {
        val pasta = File(cacheDir, "compartilhar").apply { mkdirs() }
        pasta.listFiles()?.forEach { it.delete() }
        val arquivo = File(pasta, nomeSeguro(nome)).apply { writeBytes(dados) }
        val uri = FileProvider.getUriForFile(this, "$packageName.arquivos", arquivo)
        val envio = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            if (texto.isNotBlank()) putExtra(Intent.EXTRA_TEXT, texto)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(envio, "Enviar relatório"))
    }

    private fun aviso(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    /** Confere a senha em segundo plano (leva alguns segundos) e responde à tela por window.respostaLogin. */
    private fun conferirSenha(tarefa: () -> JSONObject) {
        if (!conferindoSenha.compareAndSet(false, true)) return       // toque duplo
        Thread {
            val resposta = try {
                tarefa()
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("erro", "Erro no login (${e.javaClass.simpleName}). Avise o Kevin.")
            }
            conferindoSenha.set(false)
            runOnUiThread { web.evaluateJavascript("window.respostaLogin && respostaLogin($resposta)", null) }
        }.start()
    }

    /** Objeto `AndroidApp` visto pelo JavaScript (inicio.html e ponte.js). Chamadas chegam fora da thread da tela. */
    inner class Ponte {
        @JavascriptInterface
        fun versao(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) { "?" }

        // ---------- login por técnico ----------
        @JavascriptInterface
        fun sessao(): String = acesso.sessao().toString()

        @JavascriptInterface
        fun entrar(login: String, senha: String) = conferirSenha {
            acesso.atualizarAcessos()          // login criado ou resetado agora há pouco; sem internet, usa a lista guardada
            acesso.entrar(login, senha)
        }

        @JavascriptInterface
        fun trocarSenha(nova: String, repetida: String) = conferirSenha { acesso.trocarSenha(nova, repetida) }

        @JavascriptInterface
        fun sair() = acesso.sair()

        /** Baixa acessos e dados em segundo plano; responde por window.respostaSincronia. */
        @JavascriptInterface
        fun sincronizar() = runOnUiThread { this@MainActivity.sincronizar() }

        /** Abre o checklist do técnico logado, com os POPs dele. */
        @JavascriptInterface
        fun abrirMeuChecklist() = runOnUiThread { web.loadUrl(URL_MEU) }

        /** Dados do técnico logado (JSON), ou "" se ainda não baixou. */
        @JavascriptInterface
        fun dadosTecnico(): String = try { acesso.resumo() ?: "" } catch (e: Exception) { "" }

        /** Botão da tela inicial: atualizar (se já achou versão nova) ou procurar de novo. */
        @JavascriptInterface
        fun atualizar() = runOnUiThread {
            val nova = atualizacao
            if (nova != null) perguntarAtualizacao(nova) else conferirAtualizacao(Motivo.BOTAO)
        }

        /** {"situacao": "conferindo"|"atualizado"|"nova"|"falhou", "nova": "1.0.13"} */
        @JavascriptInterface
        fun estadoVersao(): String = this@MainActivity.estadoVersao

        @JavascriptInterface
        fun voltarInicio() = runOnUiThread { web.loadUrl(URL_CONTA) }

        @JavascriptInterface
        fun aviso(msg: String) = this@MainActivity.aviso(msg)

        /** Download do checklist (ex.: o PDF do jsPDF): salva em Downloads/Checklists Unifique e oferece enviar. */
        @JavascriptInterface
        fun salvarArquivo(nome: String, mime: String, base64: String) {
            val dados = Base64.decode(base64, Base64.DEFAULT)
            if (mime == "application/pdf" && acesso.podeEnviar() && entregarRelatorio(nome, dados)) return
            runOnUiThread {
                try {
                    salvarEmDownloads(nome, mime, dados)
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Arquivo salvo ✔")
                        .setMessage("\"$nome\" foi salvo em Downloads › Checklists Unifique.\n\nQuer enviar agora pelo WhatsApp?")
                        .setPositiveButton("Enviar") { _, _ -> compartilharArquivo(nome, mime, dados, "") }
                        .setNegativeButton("Agora não", null)
                        .show()
                } catch (e: Exception) {
                    aviso("Não consegui salvar: ${e.message}")
                }
            }
        }

        // ---------- vídeos dos checklists (o botão 🎥 só aparece se podeVideo() disser que sim) ----------
        @JavascriptInterface
        fun podeVideo(): Boolean = acesso.podeEnviar()

        @JavascriptInterface
        fun gravarVideo(rascunho: String, chave: String) = runOnUiThread { abrirCameraDeVideo(rascunho.take(40), chave.take(400)) }

        /** [{id, chave, segundos, estado, erro}] dos vídeos deste rascunho. */
        @JavascriptInterface
        fun videos(rascunho: String): String = try { acesso.listaVideos(rascunho) } catch (e: Exception) { "[]" }

        @JavascriptInterface
        fun removerVideo(id: String) = acesso.videos.soltar(id)

        @JavascriptInterface
        fun verVideo(id: String) = runOnUiThread {
            val arquivo = acesso.videos.arquivo(id)
            if (arquivo == null) aviso("Este vídeo já foi enviado e saiu do celular.")
            else try {
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(FileProvider.getUriForFile(this@MainActivity, "$packageName.arquivos", arquivo), "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (e: Exception) { aviso("Não achei um aplicativo para abrir o vídeo.") }
        }

        /** Chamado logo antes de salvar o PDF: [{id, nome, secao, pergunta}]. */
        @JavascriptInterface
        fun videosNoRelatorio(lista: String) { videosDoRelatorio = lista }

        /** Chamado logo antes de salvar o PDF: marca do rascunho de onde ele saiu (ponte.js). */
        @JavascriptInterface
        fun rascunhoDoRelatorio(marca: String) { rascunhoDoPdf = marca.take(40) }

        /** Relatórios do técnico e a situação de cada um (lista JSON). */
        @JavascriptInterface
        fun relatorios(): String = try { acesso.relatorios() } catch (e: Exception) { "[]" }

        // ---------- gestor ----------
        /** {painel, decisoes}: a última lista baixada e o que foi decidido aqui e o PC ainda não aplicou. */
        @JavascriptInterface
        fun gestorPainel(): String = try { acesso.painelDoGestor() } catch (e: Exception) { "{\"painel\":null,\"decisoes\":[]}" }

        /** Baixa a lista; responde por window.respostaPainel. Sem lista na caixa, confere se o acesso foi bloqueado no PC. */
        @JavascriptInterface
        fun gestorAtualizar() = responder("respostaPainel") {
            val situacao = acesso.atualizarPainel()
            if (situacao == "sem_painel") runOnUiThread { this@MainActivity.sincronizar() }
            if (situacao == "ok" && acesso.temDecisaoNaFila()) EnvioWorker.agendar(applicationContext, agora = true)
            JSONObject().put("situacao", if (situacao == "sem_painel") "ok" else situacao)
        }

        /** "" = guardada; sai do celular assim que houver internet. */
        @JavascriptInterface
        fun gestorDecidir(id: String, aprovar: Boolean, motivo: String, mesmo: Boolean): String = try {
            acesso.decidir(id, aprovar, motivo, mesmo)
            EnvioWorker.agendar(applicationContext, agora = true)
            ""
        } catch (e: Exception) { "Não consegui guardar a decisão: ${e.message}" }

        /** Teste ou engano: o PC apaga o relatório e o rascunho sai do celular do técnico. */
        @JavascriptInterface
        fun gestorDescartar(id: String): String = try {
            acesso.decidir(id, aprovar = false, motivo = "", mesmo = false, descartar = true)
            EnvioWorker.agendar(applicationContext, agora = true)
            ""
        } catch (e: Exception) { "Não consegui guardar a decisão: ${e.message}" }

        /** Agendar, criar atividade ou editar o plantão no Integra: o PC faz. Devolve {n} ou {erro}. */
        @JavascriptInterface
        fun gestorComando(tipo: String, dados: String): String = try {
            val n = acesso.comandar(tipo, dados)
            EnvioWorker.agendar(applicationContext, agora = true)
            JSONObject().put("n", n).toString()
        } catch (e: Exception) { JSONObject().put("erro", "Não consegui guardar o pedido: ${e.message}").toString() }

        @JavascriptInterface
        fun gestorDesistir(n: String) { acesso.desistirComando(n) }

        /** Copia para a área de transferência (para colar no WhatsApp). */
        @JavascriptInterface
        fun copiar(texto: String) = runOnUiThread {
            val area = getSystemService(android.content.ClipboardManager::class.java)
            area.setPrimaryClip(android.content.ClipData.newPlainText("Gestão Infra", texto))
            aviso("Copiado.")
        }

        /** Abre o ditado do Android; o texto volta por window.respostaVoz({texto}). */
        @JavascriptInterface
        fun ouvir() = runOnUiThread {
            val pedido = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Fale a descrição da atividade")
            try { ouvirVoz.launch(pedido) }
            catch (e: Exception) { web.evaluateJavascript("window.respostaVoz && respostaVoz(${JSONObject().put("erro", "Este celular não tem o ditado do Google.")})", null) }
        }

        @JavascriptInterface
        fun gestorReenviar(id: String) {
            acesso.reenviarDecisao(id)
            EnvioWorker.agendar(applicationContext, agora = true)
        }

        /** Baixa o PDF; responde por window.respostaRelatorio({id, paginas} ou {id, erro}). As páginas saem de /relatorio/<id>/<n>.jpg. */
        @JavascriptInterface
        fun gestorAbrir(id: String) = responder("respostaRelatorio") { abrirRelatorio(id) }

        @JavascriptInterface
        fun gestorFechar() { fecharRelatorio() }

        @JavascriptInterface
        fun enviarRelatorios() {
            EnvioWorker.agendar(applicationContext, agora = true)
            this@MainActivity.aviso("Enviando… pode continuar usando o app.")
        }

        /** Plano B: manda a cópia que está em Downloads por outro aplicativo. */
        @JavascriptInterface
        fun compartilharCopia(copia: String) = runOnUiThread {
            try {
                val uri = Uri.parse(copia)
                require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, "Enviar relatório"))
            } catch (e: Exception) {
                aviso("Não achei a cópia em Downloads. Gere o relatório de novo.")
            }
        }

        /** navigator.share com arquivo (enviar o PDF). */
        @JavascriptInterface
        fun compartilhar(nome: String, mime: String, base64: String, texto: String) {
            val dados = Base64.decode(base64, Base64.DEFAULT)
            runOnUiThread {
                try {
                    compartilharArquivo(nome, mime, dados, texto)
                } catch (e: Exception) {
                    aviso("Não consegui compartilhar: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun compartilharTexto(texto: String) = runOnUiThread {
            val envio = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, texto) }
            startActivity(Intent.createChooser(envio, "Enviar"))
        }
    }
}
