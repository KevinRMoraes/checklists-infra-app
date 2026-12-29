package br.com.unifique.checklists

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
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
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Checklists Unifique — fase 1 (28/12/2026).
 *
 * Roda o MESMO checklist .html que o Gestão Infra gera, num navegador interno nosso, com o que o visualizador
 * do WhatsApp bloqueia: câmera (campo de foto), fotos do rascunho (IndexedDB, que exige "contexto seguro"),
 * salvar o PDF e compartilhar pelo WhatsApp.
 *
 * As páginas são servidas em https://appassets.androidplatform.net/ (WebViewAssetLoader): é um endereço https
 * "de mentira", só dentro do app, mas conta como contexto seguro — sem internet, sem servidor.
 *   /app/...   -> arquivos do próprio app (inicio.html, ponte.js)
 *   /dados/... -> checklist.html que o técnico carregou (cópia guardada no armazenamento interno do app)
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val URL_INICIO = "https://$HOST/app/inicio.html"
        private const val URL_CONTA = "$URL_INICIO?conta=1"        // tela inicial sem pular para o checklist
        private const val URL_MEU = "https://$HOST/dados/meu-checklist.html"   // montado na hora, nunca gravado aberto
        private const val INTERVALO_SINCRONIA_MS = 10 * 60_000L
        private const val URL_CHECKLIST = "https://$HOST/dados/checklist.html"
        private const val PREFS = "checklist"
        private const val ESTADO_URI_FOTO = "uri_foto"
        // Atualização automática (etapa 1): última versão publicada no GitHub (Releases do repositório do app)
        private const val URL_ULTIMA_VERSAO = "https://api.github.com/repos/KevinRMoraes/checklists-infra-app/releases/latest"
        private const val URL_JSPDF_CDN = "https://cdnjs.cloudflare.com/ajax/libs/jspdf/2.5.1/jspdf.umd.min.js"
    }

    private lateinit var web: WebView
    private var callbackArquivo: ValueCallback<Array<Uri>>? = null
    private var uriFoto: Uri? = null
    private var geoPendente: Pair<String, GeolocationPermissions.Callback>? = null

    private var atualizacao: Atualizacao? = null           // versão nova encontrada no GitHub (ou null)
    private var baixandoAtualizacao = false

    private val acesso by lazy { Acesso(applicationContext) }      // login por técnico (fase 2)
    private val conferindoSenha = AtomicBoolean(false)
    private val sincronizando = AtomicBoolean(false)
    private var ultimaSincronia = 0L

    data class Atualizacao(val codigo: Long, val nome: String, val urlApk: String, val notas: String)

    private val pastaDados by lazy { File(filesDir, "publico").apply { mkdirs() } }

    private val carregador by lazy {
        WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/app/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/dados/", WebViewAssetLoader.InternalStoragePathHandler(this, pastaDados))
            .build()
    }

    // ---------- resultados de outras telas (câmera, seletor de arquivo, permissão de GPS) ----------
    private val tirarFoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        entregarArquivo(if (ok) uriFoto else null)
    }
    private val escolherArquivo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        entregarArquivo(uri)
    }
    private val escolherChecklist = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importarChecklist(uri)
    }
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
                        web.url == URL_MEU || web.url?.startsWith(URL_CHECKLIST) == true -> web.loadUrl(URL_CONTA)
                        else -> finish()
                    }
                }
            }
        })

        if (savedInstanceState == null) verificarAtualizacao(perguntar = true)
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        if (web.url == null) web.loadUrl(URL_INICIO)
        tratarIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        uriFoto?.let { outState.putString(ESTADO_URI_FOTO, it.toString()) }
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        // app que ficou dias aberto em segundo plano também recebe POP novo
        if (System.currentTimeMillis() - ultimaSincronia > INTERVALO_SINCRONIA_MS && web.url == URL_MEU) sincronizar()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        tratarIntent(intent)
    }

    /** "Abrir com" / "Compartilhar" o .html a partir do WhatsApp ou do app Arquivos. */
    private fun tratarIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            else -> null
        }
        if (uri != null) {
            intent?.action = null          // não importar de novo ao girar a tela
            importarChecklist(uri)
        }
    }

    // ---------- atualização automática ----------
    private fun codigoVersaoAtual(): Long = try {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    } catch (e: Exception) { 0L }

    /** Consulta o GitHub em segundo plano. Sem internet ou sem versão nova: não faz nada. */
    private fun verificarAtualizacao(perguntar: Boolean, avisarSeNada: Boolean = false) {
        Thread {
            val nova = try {
                val con = (URL(URL_ULTIMA_VERSAO).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                val json = JSONObject(con.inputStream.bufferedReader().use { it.readText() })
                con.disconnect()
                val tag = json.optString("tag_name")                      // "v1.0.12" -> código 12
                val codigo = tag.substringAfterLast('.').toLongOrNull() ?: 0L
                val assets = json.optJSONArray("assets")
                var url = ""
                for (i in 0 until (assets?.length() ?: 0)) {
                    val a = assets!!.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
                }
                if (codigo > codigoVersaoAtual() && url.isNotBlank())
                    Atualizacao(codigo, tag.removePrefix("v"), url, json.optString("body").take(400))
                else null
            } catch (e: Exception) { null }
            runOnUiThread {
                atualizacao = nova
                web.evaluateJavascript("window.mostrarAtualizacao && mostrarAtualizacao(${if (nova != null) JSONObject.quote(nova.nome) else "null"})", null)
                if (nova != null && perguntar) perguntarAtualizacao(nova)
                else if (nova == null && avisarSeNada) aviso("Você já está na versão mais nova ✔")
            }
        }.start()
    }

    private fun perguntarAtualizacao(nova: Atualizacao) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("Nova versão disponível")
            .setMessage("Versão ${nova.nome} do app (você está na ${Ponte().versao()}).\n\n" +
                (if (nova.notas.isNotBlank()) "O que mudou: ${nova.notas}\n\n" else "") +
                "O rascunho e o checklist carregado continuam depois de atualizar.")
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

    // ---------- câmera e seletor de arquivo ----------
    private fun abrirCamera() {
        val pasta = File(cacheDir, "fotos").apply { mkdirs() }
        pasta.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 2 * 24 * 3600 * 1000L }
            ?.forEach { it.delete() }      // limpa fotos antigas do cache
        val arquivo = File(pasta, "foto_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.arquivos", arquivo)
        uriFoto = uri
        tirarFoto.launch(uri)
    }

    private fun abrirSeletor(tipos: List<String>) {
        val mimes = tipos.filter { it.contains("/") }.ifEmpty { listOf("*/*") }.toMutableList()
        if (tipos.any { it.startsWith(".") } && "*/*" !in mimes) mimes.add("*/*")   // ex.: accept=".json"
        escolherArquivo.launch(mimes.toTypedArray())
    }

    // ---------- carregar o checklist ----------
    private fun importarChecklist(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("arquivo vazio")
            val inicio = String(bytes, 0, minOf(bytes.size, 4000), Charsets.UTF_8)
            if (!inicio.contains("<html", ignoreCase = true) || !inicio.contains("Checklist", ignoreCase = true)) {
                AlertDialog.Builder(this)
                    .setTitle("Arquivo não reconhecido")
                    .setMessage("Este arquivo não parece ser um checklist da Unifique. Carregue o .html que o Kevin mandou.")
                    .setPositiveButton("OK", null).show()
                return
            }
            File(pastaDados, "checklist.html").writeBytes(bytes)
            val agora = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR")).format(Date())
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("nome", nomeDoArquivo(uri) ?: "checklist.html")
                .putString("importadoEm", agora)
                .apply()
            web.clearCache(false)          // garante que abre o arquivo novo, não o anterior
            aviso("Checklist carregado ✔")
            web.loadUrl(URL_CHECKLIST)
        } catch (e: Exception) {
            AlertDialog.Builder(this)
                .setTitle("Não consegui carregar")
                .setMessage("Erro ao ler o arquivo: ${e.message}")
                .setPositiveButton("OK", null).show()
        }
    }

    private fun nomeDoArquivo(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) { null }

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

        @JavascriptInterface
        fun infoChecklist(): String {
            val p = getSharedPreferences(PREFS, MODE_PRIVATE)
            val tem = File(pastaDados, "checklist.html").exists()
            return JSONObject()
                .put("tem", tem)
                .put("nome", p.getString("nome", "") ?: "")
                .put("importadoEm", p.getString("importadoEm", "") ?: "")
                .toString()
        }

        @JavascriptInterface
        fun importar() = runOnUiThread {
            escolherChecklist.launch(arrayOf("text/html", "application/octet-stream", "*/*"))
        }

        /** Botão da tela inicial: atualizar (se já achou versão nova) ou procurar de novo. */
        @JavascriptInterface
        fun atualizar() = runOnUiThread {
            val nova = atualizacao
            if (nova != null) perguntarAtualizacao(nova) else verificarAtualizacao(perguntar = true, avisarSeNada = true)
        }

        @JavascriptInterface
        fun abrirChecklist() = runOnUiThread { web.loadUrl(URL_CHECKLIST) }

        @JavascriptInterface
        fun voltarInicio() = runOnUiThread { web.loadUrl(URL_CONTA) }

        @JavascriptInterface
        fun aviso(msg: String) = this@MainActivity.aviso(msg)

        /** Download do checklist (ex.: o PDF do jsPDF): salva em Downloads/Checklists Unifique e oferece enviar. */
        @JavascriptInterface
        fun salvarArquivo(nome: String, mime: String, base64: String) {
            val dados = Base64.decode(base64, Base64.DEFAULT)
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
