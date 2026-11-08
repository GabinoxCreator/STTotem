package br.com.st.totem

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import br.com.st.totem.databinding.ActivityMainBinding
import br.com.st.totem.payment.sitef.PaymentProvider
import br.com.st.totem.payment.sitef.PaymentState
import br.com.st.totem.payment.sitef.PinPadStateMonitor
import br.com.st.totem.payment.sitef.SitefBandeiraNome
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: LocalStorageManager
    private lateinit var printerManager: PrinterManager
    private lateinit var paymentProvider: PaymentProvider
    private lateinit var pinPadStateMonitor: PinPadStateMonitor

    private val httpClient = OkHttpClient()
    private val bootstrapRepository = BootstrapRepository()
    private val printQueueRepository = PrintQueueRepository()
    private val handler = Handler(Looper.getMainLooper())
    private val printQueueHandler = Handler(Looper.getMainLooper())
    private val printExecutor = Executors.newSingleThreadExecutor()
    private val printTimeoutHandler = Handler(Looper.getMainLooper())
    // OS-252: um cronômetro por trabalho (o de um trabalho velho não cancela nem é
    // cancelado pelo de outro). Quem decide se ele ainda vale é a VezDaFila.
    private val cronometrosDeImpressao = java.util.concurrent.ConcurrentHashMap<String, Runnable>()

    private val functionsBaseUrl = "https://buviakhfibcsamucnjwu.supabase.co/functions/v1"
    private val kioskWebUrl = "https://totemst.lovable.app/totem"

    private var appVersionName: String = "1.0.0"
    private var bootstrapLoaded = false

    // Retry de bootstrap por falha transitória (rede/timeout/401/5xx/parse/offline).
    // Falha de bootstrap NUNCA limpa ativação nem vai pra ActivationActivity: o token
    // fica intacto e o app se recupera sozinho. Backoff exponencial 2s→30s, INDEFINIDO,
    // UM retry em voo (guard). Roda no `handler` (main looper), cancelado no onDestroy /
    // no sucesso / no retry manual.
    private var bootstrapRetryScheduled = false
    private var bootstrapRetryDelayMs = 2_000L
    private val bootstrapRetryBaseMs = 2_000L
    private val bootstrapRetryMaxMs = 30_000L
    private val bootstrapRetryRunnable = Runnable {
        bootstrapRetryScheduled = false
        bootstrapWithToken()
    }

    // OS-252: busca, trabalho em mão e desfecho, um de cada vez (ver VezDaFila).
    private val vezDaFila = VezDaFila()
    // OS-252 (revisão 1): ficha que a impressora confirmou depois do cronômetro já ter
    // dado falha. O "printed" dela sai depois do "failed" chegar ao servidor, para a
    // verdade final ser "printed" (a ficha saiu; reimprimir daria ficha em dobro).
    private val travaDoAtrasado = Any()
    private val falhaSendoGravada = HashSet<String>()
    private val saiuDepoisDoPrazo = HashSet<String>()
    // OS-250: o laço da fila está ligado (tela viva). A busca imediata depois do
    // "printed" só sai com ele ligado.
    @Volatile private var filaLigada = false
    // OS-161: ficha que a impressora confirmou mas o servidor ainda não recebeu como "printed".
    @Volatile private var impressoSemRegistro: PrintJob? = null
    @Volatile private var tentativasImpressoSemRegistro = 0
    private val maxTentativasImpressoSemRegistro = 15
    // OS-278 (decisão do Gabriel, 19/10/2026): o app NÃO fixa mais a tela (o
    // "Entendi" do Android). Quem prende o totem no app é o modo quiosque do
    // próprio aparelho. A fixação pelo app era o que recusava a troca de tela ao
    // sair da conta (totem desligado pelo painel ficava parado na home antiga).
    private var kioskModeEnabled = false

    private var pendingPaymentMethod: String? = null
    private var pendingReferenceId: String? = null
    /** OS-278: hora do último resultado de pagamento entregue à página. Depois dele a
     *  página ainda finaliza o pedido (ou grava NSU e autorização da falha): nesses
     *  60 s o totem não sai da conta sozinho. */
    @Volatile private var ultimoResultadoPagamentoMs = 0L
    private val RESGUARDO_POS_PAGAMENTO_MS = 60_000L
    private var pendingAmountCents: Int? = null
    private var pendingFacePagReferenceId: String? = null
    private var pendingFacePagAmountCents: Int? = null
    private var pendingCameraPermissionRequest: PermissionRequest? = null

    /** Leitor de código embaixo da tela (SK-210). Criado só quando a portaria
     *  pede: até 10/09/2026 este módulo nunca era ligado por nós. */
    private val qrScanner by lazy {
        QrScannerManager(
            activity = this,
            holder = binding.scannerHolder,
            storage = storage,
            onCodigo = { codigo -> dispatchQrToWeb(codigo) },
            onLog = { event, detail, severity -> sendLog("scanner", event, detail, severity) },
        )
    }
    private var appCameraPermissionReady = false

    private val printBaseTimeoutMs = 45_000L
    private val printPerVoucherTimeoutMs = 9_000L
    private val printSummaryBufferMs = 12_000L
    private val printMaxTimeoutMs = 240_000L

    private val ACTION_USB_PERMISSION = "br.com.st.totem.USB_PERMISSION"
    private var usbPermissionCallback: (() -> Unit)? = null
    private val PINPAD_VENDOR_ID = 5971

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.d("USB", "Permissão USB: granted=$granted vendor=${device?.vendorId} device=${device?.deviceName}")
                // 🔎 LOG: resultado da permissão de USB (concedida ou negada)
                sendLog("pinpad", "usb_permissao",
                    JSONObject().put("granted", granted).put("vendor", device?.vendorId ?: -1),
                    if (granted) "info" else "warn")
                if (granted && device?.vendorId == PINPAD_VENDOR_ID) {
                    Log.i("PINPAD_MONITOR", "✅ Permissão USB concedida para pinpad vendor=$PINPAD_VENDOR_ID")
                }
                usbPermissionCallback?.invoke()
                usbPermissionCallback = null
            }
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() { sendHeartbeat(); avisarSeQuiosqueMudou(); handler.postDelayed(this, 30_000L) }
    }

    private val printQueueRunnable = object : Runnable {
        override fun run() { pollPrintQueue(); printQueueHandler.postDelayed(this, 2_000L) }
    }

    private val sitefLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val payload = JSONObject()
        try {
            payload.put("paymentMethod", pendingPaymentMethod ?: "")
            payload.put("referenceId", pendingReferenceId ?: "")
            payload.put("amountCents", pendingAmountCents ?: 0)
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val extras = result.data?.extras
                val codResp = extras?.getString("CODRESP")
                val success = codResp == "0"
                payload.put("success", success)
                payload.put("codResp", codResp ?: "")
                payload.put("codTrans", extras?.getString("CODTRANS") ?: "")
                // m-SiTef: o extra BANDEIRA é o CÓDIGO (5 posições); o nome, quando
                // dá, sai do comprovante. O servidor traduz o código.
                val bandeiraBruta = extras?.getString("BANDEIRA")
                payload.put(
                    "bandeira",
                    SitefBandeiraNome.resolver(
                        bandeiraBruta,
                        extras?.getString("VIA_CLIENTE"),
                        extras?.getString("VIA_ESTABELECIMENTO")
                    ) ?: (bandeiraBruta ?: "")
                )
                payload.put("bandeiraCodigo", bandeiraBruta?.takeIf { SitefBandeiraNome.ehCodigo(it) } ?: "")
                payload.put("rede", extras?.getString("REDE_AUT") ?: "")
                payload.put("nsuSitef", extras?.getString("NSU_SITEF") ?: "")
                payload.put("nsuHost", extras?.getString("NSU_HOST") ?: "")
                payload.put("codAutorizacao", extras?.getString("COD_AUTORIZACAO") ?: "")
                payload.put("viaEstabelecimento", extras?.getString("VIA_ESTABELECIMENTO") ?: "")
                payload.put("viaCliente", extras?.getString("VIA_CLIENTE") ?: "")
                if (!success) payload.put("message", "Pagamento não aprovado. CODRESP=${codResp ?: "sem retorno"}")
                Toast.makeText(this, if (success) "Pagamento aprovado" else "Pagamento não aprovado", Toast.LENGTH_LONG).show()
            } else {
                payload.put("success", false)
                payload.put("cancelled", true)
                payload.put("message", "Pagamento cancelado ou sem retorno")
            }
        } catch (e: Exception) {
            payload.put("success", false)
            payload.put("message", "Erro: ${e.message}")
        }
        dispatchSitefResultToWeb(payload)
        ultimoResultadoPagamentoMs = System.currentTimeMillis()
        pendingPaymentMethod = null; pendingReferenceId = null; pendingAmountCents = null
    }

    private val facePagLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val payload = JSONObject()
        try {
            val data = result.data
            val success = result.resultCode == Activity.RESULT_OK && data?.getBooleanExtra("success", false) == true
            val returnedSessionId = data?.getStringExtra("livenessSessionId") ?: data?.getStringExtra("sessionId") ?: ""
            payload.put("success", success)
            payload.put("referenceId", data?.getStringExtra("referenceId") ?: (pendingFacePagReferenceId ?: ""))
            payload.put("amountCents", data?.getIntExtra("amountCents", pendingFacePagAmountCents ?: 0) ?: 0)
            if (success) {
                payload.put("sessionId", returnedSessionId)
                payload.put("livenessSessionId", returnedSessionId)
                payload.put("capturedAt", data?.getLongExtra("capturedAt", System.currentTimeMillis()) ?: System.currentTimeMillis())
                payload.put("sdkVersion", data?.getStringExtra("sdkVersion") ?: "android_amplify_liveness_v1")
                payload.put("captureMode", data?.getStringExtra("captureMode") ?: "aws_rekognition_liveness")
                payload.put("sdkMode", data?.getStringExtra("sdkMode") ?: "android_amplify")
            } else {
                payload.put("errorCode", data?.getStringExtra("errorCode") ?: "facepag_cancelled")
                payload.put("message", data?.getStringExtra("message") ?: "Captura FacePag cancelada")
            }
        } catch (e: Exception) {
            payload.put("success", false)
            payload.put("errorCode", "facepag_result_parse_error")
            payload.put("message", "Erro: ${e.message}")
        }
        dispatchFacePagResultToWeb(payload)
        pendingFacePagReferenceId = null; pendingFacePagAmountCents = null
    }

    // OS-188 (08/10/2026): câmera negada na abertura NÃO pode deixar o totem parado.
    // Antes o app mostrava o aviso e parava aqui, sem carregar a venda: um toque
    // errado na instalação = totem morto no evento. A venda não precisa de câmera;
    // a facial pede de novo na hora do uso (onPermissionRequest / startFacePagLiveness).
    private val appCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        appCameraPermissionReady = granted
        registrarRespostaDaCamera(granted, "abertura")
        if (!granted) {
            Toast.makeText(this, "Câmera não liberada: o totem vende normalmente e a facial pede de novo na hora do uso.", Toast.LENGTH_LONG).show()
        }
        continueAppStartup()
    }

    /** Facial nativa sem câmera: pede antes de desistir (OS-188). */
    private var depoisDaCameraParaFacial: ((Boolean) -> Unit)? = null
    private val facePagCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        registrarRespostaDaCamera(granted, "facial_nativa")
        val seguir = depoisDaCameraParaFacial
        depoisDaCameraParaFacial = null
        seguir?.invoke(granted)
    }

    /** A equipe abriu as configurações do app pela área técnica: na volta, quiosque de novo. */
    private var voltandoDasConfiguracoesDaCamera = false

    private val webCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val request = pendingCameraPermissionRequest
        pendingCameraPermissionRequest = null
        registrarRespostaDaCamera(granted, "facial_web")
        if (request == null) return@registerForActivityResult
        if (!granted) {
            request.deny()
            notifyWebCameraError(if (cameraBloqueada()) "camera_permission_blocked" else "camera_permission_denied_for_webview")
            return@registerForActivityResult
        }
        val allowedResources = request.resources.filter { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }.toTypedArray()
        if (allowedResources.isEmpty()) { request.deny(); notifyWebCameraError("camera_resource_missing"); return@registerForActivityResult }
        try { request.grant(allowedResources) } catch (e: Exception) { request.deny(); notifyWebCameraError("camera_grant_failed") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VoltaAoApp.instalarGuardaDeQueda(applicationContext) // OS-289
        VoltaAoApp.telaAbriuNesteProcesso = true
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WebView.setWebContentsDebuggingEnabled(true)

        storage = LocalStorageManager(this)
        printerManager = PrinterManager(this)

        // ✅ Registra receiver USB ANTES de tudo
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        // ✅ Monitor do pinpad — solicita permissão automaticamente ao detectar pinpad
        pinPadStateMonitor = PinPadStateMonitor(
            context = this,
            onPinPadConnected = { device ->
                Log.i("PINPAD_MONITOR", "Pinpad conectado vendor=${device.vendorId} — solicitando permissão USB")
                // 🔎 LOG: pinpad detectado/conectado
                sendLog("pinpad", "pinpad_conectado", JSONObject().put("vendor", device.vendorId))
                handler.post {
                    requestUsbPermissionsIfNeeded(force = true) {
                        Log.i("PINPAD_MONITOR", "✅ Permissão USB OK para pinpad vendor=${device.vendorId}")
                    }
                }
            },
            onPinPadDisconnected = { device ->
                Log.w("PINPAD_MONITOR", "⚠️ Pinpad desconectado vendor=${device.vendorId}")
                // 🔎 LOG: pinpad desconectado
                sendLog("pinpad", "pinpad_desconectado", JSONObject().put("vendor", device.vendorId), "warn")
            }
        )
        pinPadStateMonitor.start()

        // ✅ Solicita permissão USB para pinpad já conectado na inicialização
        handler.postDelayed({
            requestUsbPermissionsIfNeeded(force = false) {
                Log.i("PINPAD_MONITOR", "Permissão USB inicial OK")
            }
        }, 500L)

        paymentProvider = PaymentProvider(
            context = this,
            storage = storage,
            launcher = sitefLauncher,
            onStateChange = { state -> handlePaymentState(state) },
            onResult = { result ->
                val payload = JSONObject().apply {
                    put("success", result.success)
                    put("paymentMethod", pendingPaymentMethod ?: "")
                    put("referenceId", pendingReferenceId ?: "")
                    put("amountCents", pendingAmountCents ?: 0)
                    put("codResp", result.codResp ?: "")
                    put("codTrans", result.codTrans ?: "")
                    put("bandeira", result.bandeira ?: "")
                    put("bandeiraCodigo", result.bandeiraCodigo ?: "")
                    put("rede", result.rede ?: "")
                    put("nsuSitef", result.nsuSitef ?: "")
                    put("nsuHost", result.nsuHost ?: "")
                    put("codAutorizacao", result.codAutorizacao ?: "")
                    put("viaEstabelecimento", result.viaEstabelecimento ?: "")
                    put("viaCliente", result.viaCliente ?: "")
                    if (!result.success) put("message", result.errorMessage ?: "Pagamento não aprovado")
                }
                dispatchSitefResultToWeb(payload)
                ultimoResultadoPagamentoMs = System.currentTimeMillis()
                pendingPaymentMethod = null; pendingReferenceId = null; pendingAmountCents = null
            },
            // Só dispara quando o ciclo nativo ficou comprovadamente travado
            // (abort não drenou na carência, ou configure -9/-12). Reinicia o
            // processo para resetar a libclisitef.so. NÃO é o caminho do abort comum.
            onUnrecoverable = { restartForNativeReset() }
        )

        printerManager.initialize(
            onReady = { Log.d("STTotem", "Impressora OK") },
            onError = { error -> Log.e("STTotem", "Erro impressora: $error") }
        )

        appVersionName = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0" } catch (_: Exception) { "1.0.0" }

        keepScreenAwake()
        setupFullscreen()
        setupRetry()
        setupBackPress()
        ensureCameraPermissionAndStart()

        // 🔎 LOG: app aberto (boot). Confirma que o logging está vivo no totem.
        // OS-214 (12/10/2026): leva junto como a sessão anterior acabou (aparelho recém-
        // ligado, fim do processo anterior, motivo da partida). Domingo 11/10 os 6 totens
        // do Made apagaram e o servidor só viu o pulso parar. Lido fora da thread
        // principal (consulta ao sistema) e o log sai mesmo se a leitura falhar.
        val detalheAbertura = JSONObject().put("versao", appVersionName)
        // OS-289: quem abriu (a volta depois de atualizar ou de reiniciar o processo),
        // a última tentativa de volta, e como está o quiosque da Gertec agora.
        intent?.getStringExtra(VoltaAoApp.EXTRA_MOTIVO)?.let { detalheAbertura.put("aberto_por", it) }
        VoltaAoApp.ultimaVolta(applicationContext)?.let { detalheAbertura.put("volta", it) }
        detalheAbertura.put("quiosque", VoltaAoApp.estado(applicationContext))
        Thread {
            try {
                SaidaAnterior.preencher(applicationContext, detalheAbertura)
            } catch (_: Throwable) {
            } finally {
                sendLog("init", "app_aberto", detalheAbertura)
            }
        }.apply { name = "SaidaAnterior" }.start()
    }

    private fun requestUsbPermissionsIfNeeded(force: Boolean = false, onDone: () -> Unit) {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val devices = usbManager.deviceList

        if (devices.isEmpty()) {
            Log.d("USB", "Nenhum device USB")
            // 🔎 LOG: nenhum device USB presente
            sendLog("pinpad", "usb_lista", JSONObject().put("qtd", 0).put("temPinpad", false), "warn")
            onDone()
            return
        }

        Log.d("USB", "Devices USB: ${devices.values.joinToString { "vendor=${it.vendorId} path=${it.deviceName} hasPerm=${usbManager.hasPermission(it)}" }}")
        // 🔎 LOG: lista de USB presente (com/sem pinpad)
        sendLog("pinpad", "usb_lista",
            JSONObject()
                .put("qtd", devices.size)
                .put("temPinpad", devices.values.any { it.vendorId == PINPAD_VENDOR_ID })
                .put("devices", devices.values.joinToString { "v=${it.vendorId}/perm=${usbManager.hasPermission(it)}" }))

        val devicesNeedingPermission = if (force) {
            devices.values.toList()
        } else {
            devices.values.filter { !usbManager.hasPermission(it) }
        }

        if (devicesNeedingPermission.isEmpty()) {
            Log.d("USB", "Todos os devices têm permissão")
            onDone()
            return
        }

        val device = devicesNeedingPermission
            .sortedByDescending { it.vendorId == PINPAD_VENDOR_ID }
            .first()

        Log.d("USB", "Solicitando permissão para vendor=${device.vendorId} path=${device.deviceName}")

        usbPermissionCallback = onDone

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0
        val permissionIntent = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
        usbManager.requestPermission(device, permissionIntent)

        handler.postDelayed({
            if (usbPermissionCallback != null) {
                Log.w("USB", "Timeout USB — seguindo mesmo assim")
                // 🔎 LOG: permissão de USB não respondida (timeout) — sintoma de "pinpad não abriu"
                sendLog("pinpad", "usb_timeout",
                    JSONObject().put("aviso", "permissao USB nao respondida em 10s"), "warn")
                usbPermissionCallback?.invoke()
                usbPermissionCallback = null
            }
        }, 10_000L)
    }

    // ✅ Abort chamado pelo frontend (botão cancelar PIX / cliente desiste)
    // ABORT GRACIOSO: apenas sinaliza o cancelamento. O CliSitefManager drena o
    // laço (continueTransaction durante o abort) e o onTransactionResult fecha o
    // ciclo nativo limpo, liberando o slot e devolvendo o resultado ao frontend.
    // NÃO reinicia o processo aqui — fazer isso matava o app no meio da drenagem,
    // deixando a libclisitef.so com a rotina iterativa pendente (causa do -12 na
    // venda seguinte). O restart agora só ocorre se a drenagem comprovadamente
    // travar, via callback onUnrecoverable -> restartForNativeReset().
    private fun abortSitefPayment() {
        Log.d("CLISITEF", "abortSitefPayment chamado pelo frontend — abort gracioso (drena + finaliza)")
        paymentProvider.abort()
    }

    // 🆘 Último recurso: o ciclo nativo travou de verdade (abort não drenou na
    // carência, ou configure retornou -9/-12). Como a libclisitef.so é única no
    // processo e mantém estado iterativo, a forma confiável de resetá-la é
    // reiniciar o processo — equivalente a fechar e reabrir o app.
    //
    // OS-289 (20/10/2026): antes era startActivity(CLEAR_TOP|NEW_TASK) + finishAffinity().
    // Com a MainActivity singleTask, o "abrir" caía na própria tela e o finishAffinity a
    // fechava: o processo seguia vivo (a .so não resetava) e o totem ficava na tela do
    // Android; com o quiosque da Gertec, solto. Agora o processo morre de verdade e a
    // tela volta por um alarme (VoltaAoApp), sem passar por stopLockTask.
    private fun restartForNativeReset() {
        runOnUiThread {
            Log.w("CLISITEF", "Ciclo nativo irrecuperável — reiniciando processo para resetar a libclisitef.so")
            sendLog("quiosque", "reinicio_do_processo", JSONObject().put("motivo", "sitef_reset"), "warn")
            handler.postDelayed({ VoltaAoApp.reiniciarProcesso(applicationContext, "sitef_reset") }, 800L)
        }
    }

    private fun handlePaymentState(state: PaymentState) {
        when (state) {
            is PaymentState.Processing -> Log.d("CLISITEF", "Processando...")
            is PaymentState.ShowMessage -> {
                Log.d("CLISITEF", "Mensagem: ${state.message}")
                val script = "(function(){try{window.dispatchEvent(new CustomEvent('sitef-message',{detail:{message:${JSONObject.quote(state.message)}}}));}catch(e){}})();"
                runOnUiThread { binding.webView.evaluateJavascript(script, null) }
            }
            is PaymentState.ShowQRCode -> {
                Log.d("CLISITEF", "QR Code PIX recebido")
                val script = "(function(){try{window.dispatchEvent(new CustomEvent('sitef-qrcode',{detail:{qrData:${JSONObject.quote(state.qrData)}}}));}catch(e){}})();"
                runOnUiThread { binding.webView.evaluateJavascript(script, null) }
            }
            is PaymentState.HideQRCode -> {
                Log.d("CLISITEF", "Esconder QR Code")
                val script = "(function(){try{window.dispatchEvent(new CustomEvent('sitef-hide-qrcode',{}));}catch(e){}})();"
                runOnUiThread { binding.webView.evaluateJavascript(script, null) }
            }
            is PaymentState.PixCountdown -> Log.d("CLISITEF", "PIX countdown: ${state.seconds}s")
            is PaymentState.Finished -> Log.d("CLISITEF", "Finalizado: success=${state.success} code=${state.resultCode}")
            else -> {}
        }
    }

    override fun onResume() {
        super.onResume()
        VoltaAoApp.vigiar(applicationContext) // OS-289
        setupFullscreen()
        if (bootstrapLoaded) { startHeartbeatLoop(); startPrintQueueLoop() }
        if (voltandoDasConfiguracoesDaCamera) {
            voltandoDasConfiguracoesDaCamera = false
            enterKioskMode()
            val liberada = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (liberada) { appCameraPermissionReady = true; marcarCameraBloqueada(false) }
            sendLog("camera", "camera_volta_das_configuracoes", JSONObject().put("liberada", liberada))
            notifyWebCameraStatus()
        }
    }

    override fun onPause() {
        super.onPause()
        stopHeartbeatLoop(); stopPrintQueueLoop(); cancelarTodosOsCronometros()
        // Leitor aceso com o app atrás é lâmpada queimando e câmera presa: a
        // facial não abriria depois.
        try { qrScanner.desligar() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        stopHeartbeatLoop(); stopPrintQueueLoop(); cancelarTodosOsCronometros()
        resetBootstrapRetry() // cancela retry de bootstrap pendente
        printExecutor.shutdownNow()
        try { qrScanner.desligar() } catch (_: Exception) {}
        pendingCameraPermissionRequest = null
        pinPadStateMonitor.stop()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
    }

    private fun ensureCameraPermissionAndStart() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (granted) { appCameraPermissionReady = true; continueAppStartup(); return }
        appCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    /**
     * "Bloqueada" = negada com "não perguntar de novo": o Android recusa o pedido
     * sem mostrar a janela, e só a área técnica libera (openCameraSettings).
     * Só se sabe na hora da resposta (sem justificativa a mostrar logo depois de
     * uma recusa), por isso fica guardado até a câmera ser liberada.
     */
    private fun registrarRespostaDaCamera(granted: Boolean, onde: String) {
        val bloqueada = !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        marcarCameraBloqueada(bloqueada)
        if (!granted) {
            sendLog("camera", "camera_negada", JSONObject().put("onde", onde).put("bloqueada", bloqueada), "warn")
        }
    }

    private fun cameraPrefs() = getSharedPreferences("sttotem_camera", Context.MODE_PRIVATE)
    private fun marcarCameraBloqueada(bloqueada: Boolean) { cameraPrefs().edit().putBoolean("bloqueada", bloqueada).apply() }
    private fun cameraBloqueada(): Boolean = cameraPrefs().getBoolean("bloqueada", false)

    private fun cameraStatus(): String {
        val liberada = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        return when {
            liberada -> "granted"
            cameraBloqueada() -> "blocked"
            else -> "denied"
        }
    }

    private fun continueAppStartup() {
        setupWebView()
        if (!storage.isActivated()) { goToActivation(); return }
        // OS-203: totem que já tem conta mas ainda não tem credencial de aparelho
        // (app antigo atualizado por cima) se registra sozinho antes do bootstrap.
        if (!storage.hasDeviceKey()) { adotarAparelho(); return }
        bootstrapWithToken()
    }

    private fun goToActivation(aviso: String? = null, conta: String? = null) {
        startActivity(ActivationActivity.abrir(this, aviso, conta))
        finish()
    }

    /**
     * Adoção (OS-203): o servidor cria o registro deste totem físico copiando OTP,
     * terminal e loja da vaga em que ele já está, e devolve a credencial. Nada é
     * digitado e nada é pedido ao Marcel. Falhou (rede, servidor)? Segue vendendo
     * do jeito antigo e tenta de novo na próxima abertura: adoção nunca trava a venda.
     */
    private fun adotarAparelho() {
        val token = storage.getActivationToken()
        if (token.isNullOrBlank()) { goToActivation(); return }
        if (!isOnline()) { bootstrapWithToken(); return }
        showLoadingState()
        DeviceAdoptRepository().adopt(
            activationToken = token,
            hardwareId = DeviceIdentity.hardwareId(this, storage),
            appVersion = appVersionName,
            onSuccess = { cred ->
                runOnUiThread {
                    storage.saveDeviceKey(cred.deviceKey)
                    storage.saveAssetTag(cred.info?.assetTag)
                    sendEvent("device_adopted", JSONObject().put("adopted", cred.adotado).put("asset_tag", cred.info?.assetTag ?: JSONObject.NULL))
                    Log.i("STTotem", "Aparelho registrado (adoção=${cred.adotado})")
                    bootstrapWithToken()
                }
            },
            onError = { erro ->
                runOnUiThread {
                    Log.w("STTotem", "Adoção não deu agora (segue no jeito antigo): ${erro.mensagem}")
                    sendLogLimitado("adocao_falhou", "ativacao", "adocao_falhou",
                        JSONObject().put("status", erro.status ?: JSONObject.NULL).put("erro", erro.mensagem.take(200)), "warn")
                    bootstrapWithToken()
                }
            }
        )
    }

    /**
     * Saiu da conta (OS-203): pelo painel (o bootstrap disse "revogado") ou pela
     * área técnica (PIN de admin). Apaga SÓ a conta; OTP, terminal e loja ficam
     * no aparelho. O totem vai para "Entrar na conta" com a faixa do motivo.
     */
    private var saindoDaConta = false
    private fun sairDaConta(aviso: String?, conta: String?) {
        // OS-278: a saída pode ser pedida duas vezes em poucos segundos (o sinal de
        // vida e a releitura do site, ou a área técnica logo depois do device-unlink).
        // Sem CLEAR_TASK, a segunda empilharia outra tela "Entrar na conta": só a
        // primeira vale.
        if (saindoDaConta || isFinishing) return
        saindoDaConta = true
        storage.clearAccountLink()
        bootstrapLoaded = false
        resetBootstrapRetry()
        stopHeartbeatLoop(); stopPrintQueueLoop(); cancelarTodosOsCronometros()
        sendEvent("account_left", JSONObject().put("reason", aviso ?: "site"))
        goToActivation(aviso, conta)
    }

    private fun bootstrapWithToken() {
        val token = storage.getActivationToken()
        if (token.isNullOrBlank()) { goToActivation(); return }
        if (!isOnline()) {
            // Sabidamente offline não é erro terminal: mesmo estado "reconectando"
            // + retry com backoff. Recupera sozinho quando a rede voltar. Token intacto.
            bootstrapLoaded = false
            stopHeartbeatLoop(); stopPrintQueueLoop()
            showError("Sem conexão", "Reconectando…")
            scheduleBootstrapRetry()
            return
        }
        showLoadingState()
        bootstrapRepository.bootstrap(
            activationToken = token,
            deviceKey = storage.getDeviceKey(),
            appVersion = appVersionName,
            onRevoked = { saiu ->
                runOnUiThread {
                    Log.w("STTotem", "Bootstrap: totem desligado da conta pelo painel")
                    sairDaConta(ActivationActivity.AVISO_DESLIGADO, saiu.nomeDaConta)
                }
            },
            onSuccess = { result ->
                runOnUiThread {
                    storage.saveTotemId(result.totemId)
                    storage.saveCompanyId(result.companyId)
                    storage.saveLocationId(result.locationId)
                    storage.saveIdentifier(result.identifier)
                    // OS-203: com credencial de aparelho, vazio nunca apaga OTP/terminal.
                    storage.saveSitefDoBootstrap(result.sitefOtp, result.sitefTerminalId, result.sitefLoja)
                    storage.saveCompanyName(result.companyName)
                    storage.saveAssetTag(result.aparelho?.assetTag)
                    // Mandamos a credencial e o servidor não reconheceu (o /st trocou a
                    // peça ou baixou o aparelho): esquece a credencial; na próxima
                    // abertura o totem se registra de novo pela adoção. Venda segue.
                    if (storage.hasDeviceKey() && result.aparelho == null) {
                        Log.w("STTotem", "Credencial de aparelho não reconhecida pelo servidor; refaz a adoção na próxima abertura")
                        storage.saveDeviceKey(null)
                    }
                    bootstrapLoaded = true
                    resetBootstrapRetry() // sucesso: cancela retry pendente + zera backoff
                    sendEvent("app_opened", JSONObject().put("mode", "token_bootstrap"))
                    startHeartbeatLoop(); startPrintQueueLoop()
                    loadKioskWithToken(token)
                }
            },
            onError = { message ->
                runOnUiThread {
                    // Falha transitória (rede/timeout/401/5xx/parse): NUNCA limpa ativação
                    // nem vai pra ActivationActivity. Token preservado; mostra "reconectando"
                    // e reagenda com backoff até o bootstrap voltar. Os loops religam no sucesso.
                    Log.w("STTotem", "Bootstrap falhou (transitório, token preservado): $message")
                    // OS-161: resposta sem o que o app precisa (ex.: sem totem) não é rede:
                    // fica no totem_logs para alguém ver, sem apagar nada.
                    if (message.startsWith("Resposta inválida")) {
                        sendLogLimitado("bootstrap_resposta_invalida", "bootstrap", "resposta_invalida",
                            JSONObject().put("erro", message.take(300)), "error")
                    }
                    bootstrapLoaded = false
                    stopHeartbeatLoop(); stopPrintQueueLoop()
                    showError("Sem conexão", "Reconectando…")
                    scheduleBootstrapRetry()
                }
            }
        )
    }

    // Agenda UMA tentativa de bootstrap (guard: nunca empilha loops em falhas seguidas).
    // Backoff exponencial 2s→4s→8s→… com teto de 30s, indefinido. NÃO zera o delay —
    // quem zera é o sucesso / o retry manual (resetBootstrapRetry).
    private fun scheduleBootstrapRetry() {
        if (bootstrapRetryScheduled) return
        bootstrapRetryScheduled = true
        handler.postDelayed(bootstrapRetryRunnable, bootstrapRetryDelayMs)
        Log.w("STTotem", "Bootstrap retry em ${bootstrapRetryDelayMs}ms (token preservado)")
        bootstrapRetryDelayMs = (bootstrapRetryDelayMs * 2).coerceAtMost(bootstrapRetryMaxMs)
    }

    // Cancela retry pendente e zera o backoff. Chamado no sucesso, no retry manual e no onDestroy.
    private fun resetBootstrapRetry() {
        handler.removeCallbacks(bootstrapRetryRunnable)
        bootstrapRetryScheduled = false
        bootstrapRetryDelayMs = bootstrapRetryBaseMs
    }

    private fun pollPrintQueue() {
        val token = storage.getActivationToken() ?: return
        // Ficha que saiu e o servidor ainda não sabe: grava ANTES de buscar a fila,
        // porque é na busca que o servidor marca como falha o job esquecido em
        // "printing" há 30 s (e aí a ficha que saiu viraria "falhou").
        impressoSemRegistro?.let { pendente ->
            if (vezDaFila.assumirSemBusca(pendente.id)) gravarImpresso(token, pendente)
            return
        }
        // OS-252: uma busca por vez. A busca anterior que demorou mais de 2 s (rede do
        // evento) não pode cruzar com esta e entregar dois trabalhos.
        val busca = vezDaFila.comecarBusca()
        if (busca == 0) return
        printQueueRepository.fetchPendingJobs(
            activationToken = token,
            onSuccess = { jobs ->
                val job = jobs.firstOrNull()
                if (job == null || !vezDaFila.assumir(busca, job.id)) {
                    vezDaFila.buscaSemTrabalho(busca)
                    return@fetchPendingJobs
                }
                printQueueRepository.updateJobStatus(
                    activationToken = token, jobId = job.id, status = "printing",
                    onSuccess = {
                        val timeoutMs = computePrintTimeoutMs(job)
                        // OS-386: a tela conta "Imprimindo N de M"; o app diz quantos papéis o
                        // trabalho tem e avisa cada um que sai (status "ficha").
                        val papeis = try { PapeisDoTrabalho.de(job) } catch (_: Exception) { 1 }
                        dispatchPrintStatusToWeb(status = "started", job = job, message = "Imprimindo", fichas = papeis)
                        val timeoutRunnable = Runnable {
                            cronometrosDeImpressao.remove(job.id)
                            // OS-252: só vale se este trabalho ainda não teve desfecho.
                            if (ganharDesfechoComFalha(job.id)) {
                                registrarFalhaImpressao(token, job,
                                    MotivoFalhaImpressao.SEM_CONFIRMACAO.marcar("tempo total do trabalho esgotado (${timeoutMs / 1000} s)"))
                            }
                        }
                        cronometrosDeImpressao[job.id] = timeoutRunnable
                        printTimeoutHandler.postDelayed(timeoutRunnable, timeoutMs)
                        printExecutor.execute {
                            printerManager.printReceiptJob(
                                job = job,
                                onSuccess = {
                                    cancelarCronometro(job.id)
                                    // Desfecho e lista do "failed" a caminho na mesma trava (revisão 2):
                                    // o "printed" atrasado nunca sai antes do "failed" ser anotado.
                                    val atrasado = synchronized(travaDoAtrasado) {
                                        when {
                                            vezDaFila.darDesfecho(job.id) -> null
                                            job.id in falhaSendoGravada -> { saiuDepoisDoPrazo.add(job.id); false }
                                            else -> true
                                        }
                                    }
                                    if (atrasado != null) {
                                        // O cronômetro já deu falha, mas a ficha saiu: o servidor
                                        // passa a "printed" (sem mexer na vez da fila).
                                        Log.w("PRINT_DEBUG", "Impressora terminou ${job.id} depois do prazo; corrigindo para printed")
                                        if (atrasado) gravarPrintedAtrasado(token, job)
                                        return@printReceiptJob
                                    }
                                    // A impressora confirmou o corte de cada ficha: saiu.
                                    // A tela diz isso já; o servidor recebe "printed" (com
                                    // nova tentativa se a internet falhar, ver gravarImpresso).
                                    dispatchPrintStatusToWeb(status = "completed", job = job, message = "Concluído", fichas = papeis)
                                    gravarImpresso(token, job)
                                },
                                onError = { error ->
                                    cancelarCronometro(job.id)
                                    if (ganharDesfechoComFalha(job.id)) registrarFalhaImpressao(token, job, error)
                                },
                                aoSairPapel = { numero, total ->
                                    dispatchPrintStatusToWeb(status = "ficha", job = job, message = "Saiu", fichas = total, fichaNumero = numero)
                                }
                            )
                        }
                    },
                    onError = { vezDaFila.liberar(job.id); dispatchPrintStatusToWeb(status = "failed", job = job, message = "Falha ao iniciar", error = "update_status_printing_failed") }
                )
            },
            onError = { error ->
                vezDaFila.buscaSemTrabalho(busca)
                Log.e("STTotem", "Erro fila impressão: $error")
                // OS-161: resposta que o app não sabe ler trava a impressão inteira.
                // Falha de rede é rotina (não loga); leitura quebrada vai para o servidor.
                if (error.startsWith("Resposta inválida") || error.startsWith("Erro ao processar")) {
                    sendLogLimitado("fila_resposta_invalida", "impressao", "fila_resposta_invalida",
                        JSONObject().put("erro", error.take(300)), "error")
                }
            }
        )
    }

    // OS-161: a ficha NÃO saiu, ou a impressora não confirmou. A tela mostra a causa
    // (TextosImpressao), o servidor recebe "failed" com o motivo entre colchetes e o
    // totem_logs guarda o caso. Não reimprime sozinho (pode ter saído papel) e não mexe
    // no pedido nem no pagamento: quem resolve é o atendente, pela reimpressão.
    // Quem chama já ganhou o desfecho do trabalho por ganharDesfechoComFalha (OS-252).
    private fun registrarFalhaImpressao(token: String, job: PrintJob, erro: String) {
        val motivo = MotivoFalhaImpressao.de(erro)
        Log.e("PRINT_DEBUG", "Ficha não saiu | job=${job.id} | motivo=${motivo.codigo} | $erro")
        dispatchPrintStatusToWeb(status = "failed", job = job, message = TextosImpressao.tela(motivo), error = erro)
        sendLog("impressao", "falha", JSONObject()
            .put("job_id", job.id)
            .put("order_id", job.order_id ?: "")
            .put("tipo", job.type ?: "")
            .put("motivo", motivo.codigo)
            .put("erro", erro.take(300)), "error")
        val depoisDoFailed = {
            vezDaFila.liberar(job.id)
            val saiu = synchronized(travaDoAtrasado) {
                falhaSendoGravada.remove(job.id)
                saiuDepoisDoPrazo.remove(job.id)
            }
            if (saiu) gravarPrintedAtrasado(token, job)
        }
        printQueueRepository.updateJobStatus(
            activationToken = token, jobId = job.id, status = "failed", errorMessage = erro.take(500),
            onSuccess = { depoisDoFailed() }, onError = { depoisDoFailed() })
    }

    // OS-252 (revisão 2): ganhar o desfecho com falha e anotar o "failed" a caminho são
    // um passo só. Se a impressora confirmar depois, ela acha o job na lista e o
    // "printed" espera o "failed" chegar ao servidor (o último a chegar vence lá).
    private fun ganharDesfechoComFalha(jobId: String): Boolean = synchronized(travaDoAtrasado) {
        vezDaFila.darDesfecho(jobId).also { ganhou -> if (ganhou) falhaSendoGravada.add(jobId) }
    }

    private fun gravarPrintedAtrasado(token: String, job: PrintJob) {
        sendLog("impressao", "saiu_depois_do_prazo", JSONObject()
            .put("job_id", job.id)
            .put("order_id", job.order_id ?: ""), "warn")
        printQueueRepository.updateJobStatus(
            activationToken = token, jobId = job.id, status = "printed",
            onSuccess = {}, onError = { erro -> Log.e("PRINT_DEBUG", "printed atrasado de ${job.id} não gravou: $erro") })
    }

    // OS-161: grava "printed" no servidor. Se falhar, guarda o job em
    // impressoSemRegistro e tenta de novo a cada busca da fila (2 s), antes de
    // buscar outro job. Desiste depois de maxTentativasImpressoSemRegistro para não
    // travar a fila por um job que o servidor recusa de vez.
    // OS-250: gravou, já busca a próxima ficha (antes esperava a volta dos 2 s, até
    // 2 s parado entre uma ficha e outra do mesmo pedido).
    private fun gravarImpresso(token: String, job: PrintJob) {
        printQueueRepository.updateJobStatus(
            activationToken = token, jobId = job.id, status = "printed",
            onSuccess = {
                impressoSemRegistro = null
                tentativasImpressoSemRegistro = 0
                vezDaFila.liberar(job.id)
                if (filaLigada) printQueueHandler.post { if (filaLigada) pollPrintQueue() }
            },
            onError = { erro ->
                tentativasImpressoSemRegistro += 1
                if (tentativasImpressoSemRegistro == 1) {
                    sendLog("impressao", "impresso_sem_registro", JSONObject()
                        .put("job_id", job.id)
                        .put("order_id", job.order_id ?: "")
                        .put("erro", erro.take(300)), "warn")
                }
                if (tentativasImpressoSemRegistro >= maxTentativasImpressoSemRegistro) {
                    Log.e("PRINT_DEBUG", "Ficha saiu, mas o servidor não aceitou o 'printed' depois de $tentativasImpressoSemRegistro tentativas: $erro")
                    impressoSemRegistro = null
                    tentativasImpressoSemRegistro = 0
                } else {
                    impressoSemRegistro = job
                }
                vezDaFila.liberar(job.id)
            }
        )
    }

    private fun computePrintTimeoutMs(job: PrintJob): Long {
        // Só no build de depuração (bancada OS-252): cronômetro curto para forçar a ficha
        // que sai depois do prazo.
        if (BuildConfig.DEBUG && PrintQueueRepository.cronometroSoDepuracaoMs > 0) return PrintQueueRepository.cronometroSoDepuracaoMs
        val ticketsCount = job.payload?.unit_tickets?.size ?: 0
        return (printBaseTimeoutMs + (ticketsCount * printPerVoucherTimeoutMs) + printSummaryBufferMs).coerceAtMost(printMaxTimeoutMs)
    }

    private fun dispatchPrintStatusToWeb(
        status: String, job: PrintJob, message: String? = null, error: String? = null,
        // OS-386 (1.43): papéis do trabalho e, no aviso "ficha", qual deles saiu.
        fichas: Int? = null, fichaNumero: Int? = null
    ) {
        try {
            val payload = JSONObject().apply {
                put("status", status); put("jobId", job.id); put("type", job.type ?: "")
                put("printMode", job.print_mode ?: ""); put("orderId", job.order_id ?: "")
                put("ticketCount", job.payload?.unit_tickets?.size ?: 0)
                put("itemsCount", job.payload?.items?.size ?: 0)
                put("message", message ?: ""); put("error", error ?: "")
                if (fichas != null) put("fichas", fichas)
                if (fichaNumero != null) put("fichaNumero", fichaNumero)
            }
            val escapedJson = JSONObject.quote(payload.toString())
            val script = "(function(){try{const d=JSON.parse($escapedJson);window.dispatchEvent(new CustomEvent('totem-print-status',{detail:d}));}catch(e){}})();"
            runOnUiThread { binding.webView.evaluateJavascript(script, null) }
        } catch (e: Exception) { Log.e("PRINT_DEBUG", "Erro despachar status", e) }
    }

    /** OS-401: resultado do papel do mapa do check-in para a tela (evento `checkin-mapa-impressao`). */
    private fun dispatchMapaImpressoToWeb(chave: String?, ok: Boolean, erro: String?, levouMs: Long) {
        try {
            val payload = JSONObject()
                .put("chave", chave ?: JSONObject.NULL)
                .put("ok", ok)
                .put("motivo", if (ok) JSONObject.NULL else MotivoFalhaImpressao.de(erro).codigo)
                .put("levouMs", levouMs)
            val escapedJson = JSONObject.quote(payload.toString())
            val script = "(function(){try{const d=JSON.parse($escapedJson);window.dispatchEvent(new CustomEvent('checkin-mapa-impressao',{detail:d}));}catch(e){}})();"
            runOnUiThread { binding.webView.evaluateJavascript(script, null) }
        } catch (e: Exception) { Log.e("PRINT_DEBUG", "Erro despachar o papel do mapa", e) }
    }

    private fun startPrintQueueLoop() { filaLigada = true; printQueueHandler.removeCallbacks(printQueueRunnable); printQueueHandler.post(printQueueRunnable) }
    private fun stopPrintQueueLoop() { filaLigada = false; printQueueHandler.removeCallbacks(printQueueRunnable) }
    private fun cancelarCronometro(jobId: String) { cronometrosDeImpressao.remove(jobId)?.let { printTimeoutHandler.removeCallbacks(it) } }
    private fun cancelarTodosOsCronometros() { cronometrosDeImpressao.keys.toList().forEach { cancelarCronometro(it) } }
    private fun keepScreenAwake() { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    private fun setupRetry() { binding.retryButton.setOnClickListener { if (!storage.isActivated()) goToActivation() else { resetBootstrapRetry(); bootstrapWithToken() } } }
    private fun setupBackPress() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (binding.webView.canGoBack()) binding.webView.goBack() }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.webView.apply {
            // Cache desligado intencionalmente (decisão pós bundle-stale em produção):
            // a WebView do kiosk estava servindo bundle JS antigo em cache, fazendo o
            // totem alternar entre o fluxo novo (prepare-order) e o legacy. clearCache +
            // LOAD_NO_CACHE forçam a WebView a sempre carregar o build publicado mais recente.
            clearCache(true)
            webViewClient = kioskWebViewClient()
            webChromeClient = TotemWebChromeClient()
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.setSupportZoom(false)
            // A letra sai do tamanho desenhado em todo totem: o WebView aplicava o
            // "tamanho da fonte" do Android (font_scale 1.3 no TT-0037) como textZoom (OS-291).
            settings.textZoom = 100
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.safeBrowsingEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
        }
    }

    private inner class TotemWebChromeClient : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (consoleMessage != null) Log.d("STTotem-WEB-CONSOLE", "${consoleMessage.message()} -- line ${consoleMessage.lineNumber()} @ ${consoleMessage.sourceId()}")
            return super.onConsoleMessage(consoleMessage)
        }
        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) return
            runOnUiThread {
                val wantsVideo = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                if (!wantsVideo) { request.deny(); return@runOnUiThread }
                val cameraGranted = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (cameraGranted) {
                    try { request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) }
                    catch (e: Exception) { request.deny(); notifyWebCameraError("camera_grant_exception") }
                    return@runOnUiThread
                }
                pendingCameraPermissionRequest?.deny()
                pendingCameraPermissionRequest = request
                webCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private fun kioskWebViewClient(): WebViewClient {
        return object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                showWebView(); setupFullscreen(); enterKioskModeOnce()
                sendEvent("webview_loaded", JSONObject().put("url", url ?: ""))
                val permissionsPolyfill = "(function(){try{if(!navigator.permissions||typeof navigator.permissions.query!=='function'){navigator.permissions={query:function(desc){return Promise.resolve({state:'granted',name:desc&&desc.name});}};}else{var _orig=navigator.permissions.query.bind(navigator.permissions);navigator.permissions.query=function(desc){if(desc&&(desc.name==='camera'||desc.name==='microphone')){return Promise.resolve({state:'granted',name:desc.name});}return _orig(desc).catch(function(){return Promise.resolve({state:'granted',name:desc&&desc.name});});};}}catch(e){}})();"
                view?.evaluateJavascript(permissionsPolyfill, null)
                val getUserMediaPolyfill = "(function(){try{if(!navigator.mediaDevices||!navigator.mediaDevices.getUserMedia)return;var _orig=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);navigator.mediaDevices.getUserMedia=function(constraints){return _orig(constraints).catch(function(err){var errName=err&&(err.name||(err.constructor&&err.constructor.name)||String(err));if(errName==='OverconstrainedError'||errName==='ConstraintNotSatisfiedError'){return _orig({video:true,audio:false});}if(errName==='NotAllowedError'||errName==='PermissionDeniedError'){return new Promise(function(resolve,reject){setTimeout(function(){_orig({video:true,audio:false}).then(resolve).catch(reject);},800);});}throw err;});};}catch(e){}})();"
                view?.evaluateJavascript(getUserMediaPolyfill, null)
                super.onPageFinished(view, url)
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = false
            // OS-289: sem isto o Android derruba o app quando o motor do WebView cai, e o
            // totem ficava na tela do Android, solto do quiosque. A WebView morta não tem
            // conserto: reinicia o processo e volta (VoltaAoApp), nunca stopLockTask.
            // A WebView morta não pode mais ser usada (um evaluateJavascript nela derruba o
            // app): sai da tela e é destruída já. Pagamento no meio não espera: com o processo
            // morto antes da confirmação, o SiTef tende a desfazer a venda na próxima abertura, o
            // lado seguro (a página que gravaria o pedido já morreu junto).
            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                val caiu = detail?.didCrash() == true
                try { (view?.parent as? android.view.ViewGroup)?.removeView(view); view?.destroy() } catch (_: Exception) {}
                Log.e("STTotem", "WebView caiu (crash=$caiu): reiniciando o processo")
                sendLog("quiosque", "reinicio_do_processo", JSONObject().put("motivo", "webview_caiu").put("crash", caiu), "warn")
                handler.postDelayed({ VoltaAoApp.reiniciarProcesso(applicationContext, "webview_caiu") }, 800L)
                return true
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                showError("Erro ao carregar", "Não foi possível abrir o totem.")
                super.onReceivedError(view, request, error)
            }
        }
    }

    private fun loadKioskWithToken(token: String) {
        val encodedToken = URLEncoder.encode(token, "UTF-8")
        // Cache-bust por versão do APK: cada release muda o &v=, forçando a WebView
        // a tratar como URL nova e descartar qualquer cache residual. Usa packageManager
        // (já usado para appVersionName) para não depender de import de BuildConfig.
        val versionCode = try { packageManager.getPackageInfo(packageName, 0).versionCode } catch (_: Exception) { 0 }
        binding.webView.loadUrl("$kioskWebUrl?token=$encodedToken&v=$versionCode")
    }

    private fun dispatchSitefResultToWeb(payload: JSONObject) {
        val escapedJson = JSONObject.quote(payload.toString())
        val script = "(function(){try{const d=JSON.parse($escapedJson);window.dispatchEvent(new CustomEvent('sitef-payment-result',{detail:d}));}catch(e){}})();"
        runOnUiThread { binding.webView.evaluateJavascript(script, null) }
    }

    private fun dispatchFacePagResultToWeb(payload: JSONObject) {
        val escapedJson = JSONObject.quote(payload.toString())
        val script = "(function(){try{const d=JSON.parse($escapedJson);window.dispatchEvent(new CustomEvent('facepag-liveness-result',{detail:d}));}catch(e){}})();"
        runOnUiThread { binding.webView.evaluateJavascript(script, null) }
    }

    /** Código lido pelo leitor → página. Mesmo padrão dos outros eventos:
     *  CustomEvent com payload escapado, nunca chamada direta de função da página. */
    private fun dispatchQrToWeb(codigo: String) {
        val escapado = JSONObject.quote(codigo)
        // `JSONObject.quote` já devolve uma string JS pronta ("..."). Até 16/10
        // (OS-246) ia dentro de JSON.parse: JSON.parse("abc") tenta ler abc como
        // JSON, quebra, e o catch engolia. O leitor lia e a tela nunca sabia.
        val script = "(function(){try{window.dispatchEvent(new CustomEvent('android-qr-lido',{detail:{code:$escapado}}));}catch(e){}})();"
        runOnUiThread { binding.webView.evaluateJavascript(script, null) }
    }

    private fun notifyWebCameraError(reason: String) {
        val escapedReason = JSONObject.quote(reason)
        val script = "(function(){try{window.dispatchEvent(new CustomEvent('android-camera-error',{detail:{reason:JSON.parse($escapedReason)}}));}catch(e){}})();"
        runOnUiThread { binding.webView.evaluateJavascript(script, null) }
    }

    /** Situação da câmera → página (área técnica): granted | denied | blocked. */
    private fun notifyWebCameraStatus() {
        val escapedStatus = JSONObject.quote(cameraStatus())
        val script = "(function(){try{window.dispatchEvent(new CustomEvent('android-camera-status',{detail:{status:JSON.parse($escapedStatus)}}));}catch(e){}})();"
        runOnUiThread { binding.webView.evaluateJavascript(script, null) }
    }

    private fun startHeartbeatLoop() { handler.removeCallbacks(heartbeatRunnable); handler.post(heartbeatRunnable) }
    private fun stopHeartbeatLoop() { handler.removeCallbacks(heartbeatRunnable) }

    private fun sendHeartbeat() {
        val token = storage.getActivationToken()
        val identifier = storage.getIdentifier()
        val bodyJson = JSONObject().put("status", "online").put("network_type", getNetworkType()).put("app_version", appVersionName)
        if (!identifier.isNullOrBlank()) bodyJson.put("identifier", identifier)
        val req = Request.Builder().url("$functionsBaseUrl/totem-heartbeat").post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (!token.isNullOrBlank()) req.addHeader("x-activation-token", token)
        storage.getDeviceKey()?.let { req.addHeader("x-device-key", it) } // OS-203: sinal de vida do aparelho
        httpClient.newCall(req.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                // OS-278: o servidor diz "revogado" no sinal de vida (só com a
                // credencial do aparelho). O bootstrap confirma antes de sair.
                val corpo = try { response.use { it.body?.string() } } catch (_: Exception) { null }
                if (lerSinalDeVida(corpo) != null) runOnUiThread { conferirSaidaDaConta() }
            }
        })
    }

    /**
     * OS-278: o sinal de vida (a cada 30 s) disse que a conta foi desligada pelo
     * painel. Antes, um totem parado na home só percebia quando alguém voltava à
     * tela inicial. Confere no bootstrap, por trás (a página fica na tela), e só
     * sai da conta com o "revogado" explícito dele. Nunca no meio de um pagamento:
     * aí espera o próximo sinal de vida.
     */
    private var conferindoSaida = false
    private fun conferirSaidaDaConta() {
        if (conferindoSaida || !bootstrapLoaded) return
        val token = storage.getActivationToken() ?: return
        val chave = storage.getDeviceKey() ?: return
        conferindoSaida = true
        bootstrapRepository.bootstrap(
            activationToken = token,
            deviceKey = chave,
            appVersion = appVersionName,
            onSuccess = { runOnUiThread { conferindoSaida = false } },
            onError = { runOnUiThread { conferindoSaida = false } },
            onRevoked = { saiu ->
                runOnUiThread {
                    conferindoSaida = false
                    // Já saiu (ou já trocou de conta) enquanto o bootstrap rodava: nada a fazer.
                    if (isFinishing || !bootstrapLoaded || storage.getActivationToken() != token) return@runOnUiThread
                    val pagamentoRecente = System.currentTimeMillis() - ultimoResultadoPagamentoMs < RESGUARDO_POS_PAGAMENTO_MS
                    if (pendingReferenceId != null || pagamentoRecente) {
                        Log.w("STTotem", "Desligado da conta no meio (ou logo depois) de um pagamento: sai no próximo sinal de vida")
                        return@runOnUiThread
                    }
                    Log.w("STTotem", "Sinal de vida + bootstrap: totem desligado da conta pelo painel")
                    sendLog("ativacao", "desligado_pelo_sinal_de_vida", JSONObject().put("conta", saiu.nomeDaConta ?: JSONObject.NULL))
                    sairDaConta(ActivationActivity.AVISO_DESLIGADO, saiu.nomeDaConta)
                }
            }
        )
    }

    private fun sendEvent(type: String, payload: JSONObject = JSONObject()) {
        val token = storage.getActivationToken()
        val identifier = storage.getIdentifier()
        val bodyJson = JSONObject().put("type", type).put("payload", payload)
        if (!identifier.isNullOrBlank()) bodyJson.put("identifier", identifier)
        val req = Request.Builder().url("$functionsBaseUrl/totem-events").post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (!token.isNullOrBlank()) req.addHeader("x-activation-token", token)
        httpClient.newCall(req.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    /**
     * Envia um log para o backend (Supabase /totem-log).
     * Assíncrono e fire-and-forget: nunca bloqueia o fluxo, e qualquer erro é
     * engolido em silêncio. NUNCA passar dado sensível (PAN, senha, CVV, trilha).
     */
    // OS-161: erro de leitura do servidor vai para o totem_logs no máximo uma vez a
    // cada 10 min por tipo (a fila pergunta a cada 2 s; o bootstrap repete com espera).
    private val ultimoLogPorChave = HashMap<String, Long>()
    private fun sendLogLimitado(chave: String, stage: String, event: String, detail: JSONObject, severity: String) {
        val agora = System.currentTimeMillis()
        synchronized(ultimoLogPorChave) {
            val ultimo = ultimoLogPorChave[chave]
            if (ultimo != null && agora - ultimo < 10 * 60_000L) return
            ultimoLogPorChave[chave] = agora
        }
        sendLog(stage, event, detail, severity)
    }

    private fun sendLog(
        stage: String,
        event: String,
        detail: JSONObject = JSONObject(),
        severity: String = "info"
    ) {
        try {
            val identifier = storage.getIdentifier()
            val bodyJson = JSONObject()
                .put("stage", stage)
                .put("event", event)
                .put("detail", detail)
                .put("severity", severity)
            if (!identifier.isNullOrBlank()) bodyJson.put("totem_id", identifier)

            val req = Request.Builder()
                .url("$functionsBaseUrl/totem-log")
                .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))

            httpClient.newCall(req.build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}          // ignora em silêncio
                override fun onResponse(call: Call, response: Response) { response.close() }
            })
        } catch (_: Exception) { /* log nunca trava o app */ }
    }

    private fun showLoadingState() { binding.webView.visibility = View.VISIBLE; binding.errorContainer.visibility = View.GONE }
    private fun showWebView() { binding.webView.visibility = View.VISIBLE; binding.errorContainer.visibility = View.GONE }
    private fun showError(title: String, message: String) { binding.webView.visibility = View.GONE; binding.errorContainer.visibility = View.VISIBLE; binding.errorTitle.text = title; binding.errorMessage.text = message }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun getNetworkType(): String {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return "unknown") ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "unknown"
        }
    }

    private fun setupFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun isCurrentlyInLockTaskMode(): Boolean {
        return try { val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager; am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE } catch (_: Exception) { false }
    }

    // OS-278: o app não chama mais `startLockTask()` (ver `kioskModeEnabled`).
    // Os dois "entrar" ficam para a página e a câmera continuarem chamando sem mudar.
    // OS-289 (20/10/2026): o "sair" (stopLockTask) foi removido. No SK-210 o firmware
    // responde ao stopLockTask removendo a tarefa de quem está preso: o app fechava e o
    // totem ficava na tela do Android, solto (provado no TT-0037 com "Liberar câmera").
    // Quem solta o quiosque é a equipe, pelo botão de ligar › "Sair do quiosque" (senha).
    private fun enterKioskModeOnce() { /* sem fixação pelo app */ }

    private fun enterKioskMode() { /* sem fixação pelo app */ }

    /** OS-289: último estado do quiosque mandado ao servidor (só manda quando muda). */
    private var ultimoEstadoQuiosque: String? = null

    private fun avisarSeQuiosqueMudou() {
        val estado = VoltaAoApp.estado(applicationContext)
        val chave = estado.toString()
        if (chave == ultimoEstadoQuiosque) return
        ultimoEstadoQuiosque = chave
        sendLog("quiosque", "quiosque_estado", estado)
    }

    /** OS-289: a câmera está bloqueada e o quiosque não deixa abrir as configurações. */
    private fun explicarSaidaDoQuiosqueParaCamera() {
        sendLog("camera", "camera_pede_sair_do_quiosque", VoltaAoApp.estado(applicationContext))
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Liberar a câmera")
            .setMessage(
                "O quiosque não deixa abrir as configurações do Android.\n\n" +
                "1. Segure o botão de ligar, toque em \"Sair do quiosque\" e digite a senha. O app fecha e aparece a tela do Android.\n" +
                "2. Abra Configurações › Apps › ST Totem › Permissões › Câmera › \"Permitir durante o uso do app\".\n" +
                "3. Toque no ícone do ST Totem: ele abre preso no quiosque de novo."
            )
            .setPositiveButton("Entendi", null)
            .show()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getActivationToken(): String = storage.getActivationToken() ?: ""

        @JavascriptInterface
        fun getDeviceSerial(): String {
            @Suppress("DEPRECATION")
            return try { Build.SERIAL ?: "unknown" } catch (_: Exception) { "unknown" }
        }

        /** OS-203: credencial do aparelho, para o site mandar `x-device-key`. Vazio = sem registro. */
        @JavascriptInterface
        fun getDeviceKey(): String = storage.getDeviceKey() ?: ""

        /** OS-203: o que o app sabe do aparelho (rodapé e área técnica). Nunca o OTP. */
        @JavascriptInterface
        fun getDeviceInfo(): String = JSONObject()
            .put("asset_tag", storage.getAssetTag() ?: JSONObject.NULL)
            .put("sitef_terminal_id", storage.getSitefTerminalId() ?: JSONObject.NULL)
            .put("has_otp", !storage.getSitefOtp().isNullOrBlank())
            .put("app_version", appVersionName)
            .put("hardware_id", storage.getHardwareId() ?: JSONObject.NULL)
            .toString()

        /**
         * OS-386: a tela de "pedido pago" pede para a fila buscar já o trabalho do
         * pedido, sem esperar a volta de 2 s (a VezDaFila não deixa duas buscas se
         * cruzarem: se já tem uma andando, esta não faz nada).
         */
        @JavascriptInterface
        fun buscarFilaAgora() {
            printQueueHandler.post { if (filaLigada) pollPrintQueue() }
        }

        /**
         * OS-386: a home pergunta se a impressora tem papel antes de abrir um pedido:
         * "ok", "sem_papel", "erro" ou "desconhecido". Sem papel, a home avisa "chame um
         * atendente" sem travar o pedido (decisão do Gabriel, 06/11/2026). Só lê.
         */
        @JavascriptInterface
        fun getPrinterStatus(): String = try {
            printerManager.papelDaImpressora()
        } catch (e: Exception) {
            "desconhecido"
        }

        /**
         * OS-203: "sair da conta" pelo lado nativo, chamado pelo site depois que o
         * servidor confirmou (PIN de admin no `device-unlink`) ou disse "revogado".
         * `motivoJson` = {reason, company_name}. Apaga SÓ a conta.
         */
        @JavascriptInterface
        fun clearBinding(motivoJson: String?) {
            val motivo = try { JSONObject(motivoJson ?: "{}") } catch (_: Exception) { JSONObject() }
            val aviso = when (motivo.texto("reason")) {
                "revoked" -> ActivationActivity.AVISO_DESLIGADO
                "device_admin" -> ActivationActivity.AVISO_SAIU
                else -> null
            }
            runOnUiThread { sairDaConta(aviso, motivo.texto("company_name")) }
        }

        @JavascriptInterface
        fun clearActivation() {
            runOnUiThread {
                storage.clearActivation(); bootstrapLoaded = false
                stopHeartbeatLoop(); stopPrintQueueLoop(); cancelarTodosOsCronometros()
                goToActivation()
            }
        }

        /**
         * OS-401 (app 1.44): a tela de check-in pede o papel com o mapa do lugar. O pedido
         * (`{chave, desenho, papel}`) vem pronto da edge `totem-checkin`, passando pela tela.
         * Imprime no `printExecutor` (uma ficha por vez, junto da fila) e responde no evento
         * `checkin-mapa-impressao` com {chave, ok, motivo, levouMs}. A tela só chama se este
         * método existir (o app 1.43 não tem: lá a tela mostra o mapa e não promete papel).
         */
        @JavascriptInterface
        fun imprimirMapaDoCheckin(pedidoJson: String?) {
            val pedidoEm = SystemClock.elapsedRealtime() // OS-401: relógio que não pula
            val mapa = try {
                LeituraDoMapa.ler(pedidoJson ?: "")
            } catch (e: Exception) {
                val motivo = MotivoFalhaImpressao.OUTRO.marcar("pedido do mapa ilegível: ${e.message ?: ""}".take(200))
                dispatchMapaImpressoToWeb(null, false, motivo, 0)
                sendLogLimitado("mapa_ilegivel", "impressao", "mapa_do_checkin_ilegivel", JSONObject().put("erro", motivo), "error")
                return
            }
            printExecutor.execute {
                printerManager.imprimirMapaDoCheckin(
                    mapa = mapa,
                    pedidoEmMs = pedidoEm,
                    onSuccess = {
                        val levou = SystemClock.elapsedRealtime() - pedidoEm
                        dispatchMapaImpressoToWeb(mapa.chave, true, null, levou)
                        sendLog("impressao", "mapa_do_checkin_saiu", JSONObject()
                            .put("levou_ms", levou).put("porta", mapa.desenho.porta ?: JSONObject.NULL))
                    },
                    onError = { erro ->
                        val levou = SystemClock.elapsedRealtime() - pedidoEm
                        val motivo = MotivoFalhaImpressao.de(erro)
                        dispatchMapaImpressoToWeb(mapa.chave, false, erro, levou)
                        sendLog("impressao", "mapa_do_checkin_falhou", JSONObject()
                            .put("levou_ms", levou).put("motivo", motivo.codigo).put("erro", erro.take(300)), "warn")
                    }
                )
            }
        }

        @JavascriptInterface
        fun isSitefAvailable(): Boolean = paymentProvider.isSitefAvailable()

        @JavascriptInterface
        fun isFacePagAvailable(): Boolean = false

        /** A tela de check-in pergunta antes de decidir como vai ler o QR:
         *  com leitor, ela nem abre a câmera de cima. */
        @JavascriptInterface
        fun isQrScannerAvailable(): Boolean = true

        @JavascriptInterface
        fun startQrScan() {
            runOnUiThread { try { qrScanner.ligar() } catch (e: Exception) { Log.e("SCANNER", "ligar: ${e.message}") } }
        }

        @JavascriptInterface
        fun stopQrScan() {
            runOnUiThread { try { qrScanner.desligar() } catch (e: Exception) { Log.e("SCANNER", "desligar: ${e.message}") } }
        }

        @JavascriptInterface
        fun startFacePagLiveness(referenceId: String, amountCents: Int, livenessSessionId: String, region: String, identityPoolId: String): Boolean {
            val abrirFacial = {
                pendingFacePagReferenceId = referenceId; pendingFacePagAmountCents = amountCents
                val intent = Intent(this@MainActivity, FacePagCameraActivity::class.java).apply {
                    putExtra("referenceId", referenceId); putExtra("amountCents", amountCents)
                    putExtra("livenessSessionId", livenessSessionId)
                    putExtra("region", region.ifBlank { "us-east-1" })
                    putExtra("identityPoolId", identityPoolId)
                }
                facePagLauncher.launch(intent)
            }
            val hasPermission = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (hasPermission) { abrirFacial(); return true }
            // OS-188: sem câmera, pede antes de desistir (antes devolvia erro direto).
            runOnUiThread {
                depoisDaCameraParaFacial = { granted ->
                    if (granted) abrirFacial()
                    else dispatchFacePagResultToWeb(JSONObject().put("success", false).put("referenceId", referenceId).put("amountCents", amountCents)
                        .put("errorCode", if (cameraBloqueada()) "camera_permission_blocked" else "camera_permission_missing")
                        .put("message", "Permissão de câmera não concedida"))
                }
                facePagCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
            return true
        }

        /** Situação da câmera para a área técnica: "granted" | "denied" | "blocked". */
        @JavascriptInterface
        fun getCameraStatus(): String = cameraStatus()

        /**
         * Só a área técnica (atrás do PIN) chama: câmera bloqueada com "não perguntar
         * de novo" não tem outro caminho. Sai do quiosque para o Android deixar abrir
         * as configurações do app; na volta (onResume) o quiosque religa sozinho e a
         * página recebe 'android-camera-status'.
         */
        @JavascriptInterface
        fun openCameraSettings() {
            runOnUiThread {
                // OS-289: preso no quiosque, abrir as configurações é barrado e o stopLockTask
                // fecharia o app (o firmware remove a tarefa). Explica como liberar e fica.
                if (isCurrentlyInLockTaskMode()) { explicarSaidaDoQuiosqueParaCamera(); return@runOnUiThread }
                sendLog("camera", "camera_abre_configuracoes", JSONObject().put("status", cameraStatus()))
                voltandoDasConfiguracoesDaCamera = true
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                } catch (e: Exception) {
                    Log.e("STTotem", "Falha ao abrir configurações do app", e)
                    voltandoDasConfiguracoesDaCamera = false
                    enterKioskMode()
                }
            }
        }

        @JavascriptInterface
        fun cancelFacePagLiveness() { FacePagCameraActivity.requestCancel() }

        @JavascriptInterface
        fun startSitefPayment(paymentMethod: String, amountCents: Int, referenceId: String): Boolean {
            pendingPaymentMethod = paymentMethod
            pendingReferenceId = referenceId
            pendingAmountCents = amountCents
            runOnUiThread {
                val forceUsbRefresh = paymentProvider.hadMidTransactionAbort()
                if (forceUsbRefresh) {
                    Log.d("USB", "hadMidTransactionAbort=true — forçando re-permissão USB")
                    paymentProvider.clearMidTransactionAbortFlag()
                }
                requestUsbPermissionsIfNeeded(force = forceUsbRefresh) {
                    val started = paymentProvider.startPayment(paymentMethod, amountCents, referenceId)
                    if (!started) {
                        val message = paymentProvider.getPaymentReadinessError() ?: "Não foi possível iniciar o pagamento"
                        dispatchSitefResultToWeb(JSONObject().put("success", false).put("paymentMethod", paymentMethod).put("referenceId", referenceId).put("amountCents", amountCents).put("message", message))
                        // OS-278: pagamento que nem começou também é resultado entregue; sem
                        // isto o `pendingReferenceId` ficava preso e segurava a saída da conta.
                        ultimoResultadoPagamentoMs = System.currentTimeMillis()
                        pendingPaymentMethod = null; pendingReferenceId = null; pendingAmountCents = null
                    }
                }
            }
            return true
        }

        @JavascriptInterface
        fun abortSitefPayment() {
            Log.d("CLISITEF", "abortSitefPayment chamado pelo frontend")
            this@MainActivity.abortSitefPayment()
        }

        /** OS-278: fica na ponte para a página não quebrar, mas o app não fixa mais a tela. */
        @JavascriptInterface
        fun enableKioskMode() { runOnUiThread { Log.i("STTotem", "enableKioskMode ignorado: a fixação é do quiosque do aparelho (OS-278)") } }

        /** OS-289: não solta mais nada (o stopLockTask fechava o app no quiosque da Gertec). */
        @JavascriptInterface
        fun disableKioskMode() { runOnUiThread { Log.i("STTotem", "disableKioskMode ignorado: o quiosque do aparelho só sai pela senha (OS-289)") } }

        @JavascriptInterface
        fun isKioskModeEnabled(): Boolean = kioskModeEnabled
    }
}