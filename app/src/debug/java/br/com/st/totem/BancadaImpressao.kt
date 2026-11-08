package br.com.st.totem

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors

/**
 * Bancada de prova da impressão (OS-250), SÓ no build de depuração.
 *
 * Imprime trabalhos lidos de um arquivo, sem servidor e sem conta de cliente, pelo
 * MESMO PrinterManager do app, e escreve no logcat (tag BANCADA) quanto cada um levou.
 *
 * É uma tela (e não um receptor) porque o Android mata o processo sem tela aberta
 * no meio da impressão.
 *
 *   adb push rodada.json /sdcard/Android/data/br.com.st.totem.teste/files/rodada.json
 *   adb shell am start -n br.com.st.totem.teste/br.com.st.totem.BancadaImpressao \
 *       --es arquivo rodada.json --el intervalo 0
 *
 * ⚠️ Antes, `am force-stop br.com.st.totem.teste`: a bancada abre a impressora por conta
 * própria e a EasyLayer guarda UM ouvinte por processo; com a tela do app aberta junto, as
 * duas se atropelam e a fila trava (21/10, ingresso duplo parado 25 s só na bancada; pelo
 * app sozinho saiu certo).
 *
 * Falha do desenho da ficha (OS-295), forçada só neste build:
 *   adb shell am start -n br.com.st.totem.teste/br.com.st.totem.BancadaImpressao --el prazo_desenho 0
 * (0 = o desenho desiste na hora; -1 volta aos 15 s). Vale para a bancada e para o app
 * .teste aberto no mesmo processo, até ele ser fechado.
 *
 * O arquivo é uma lista de jobs no formato do GET da totem-print-queue. `intervalo`
 * (ms) é a pausa entre um job e o próximo, para imitar a ida ao servidor.
 *
 * OS-401: arquivo com nome começando por `mapa` é uma lista de pedidos do papel do
 * check-in, no formato que a tela manda à ponte (`imprimirMapaDoCheckin`): imprime cada
 * um pelo `PrinterManager.imprimirMapaDoCheckin`, em rajada, e mede (a família de 4: 4 pedidos).
 *   adb push mapa-familia.json /sdcard/Android/data/br.com.st.totem.teste/files/
 *   adb shell am start -n br.com.st.totem.teste/br.com.st.totem.BancadaImpressao --es arquivo mapa-familia.json
 *   (com `--el intervalo 1500`: um toque a cada 1,5 s; sem ele, todos os pedidos de uma vez)
 */
class BancadaImpressao : Activity() {

    private lateinit var texto: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        texto = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            setPadding(40, 80, 40, 40)
            text = "Bancada de impressão (OS-250)"
        }
        setContentView(texto)
        receber(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receber(intent)
    }

    private fun receber(intent: Intent?) {
        if (intent?.hasExtra("cronometro") == true) {
            // OS-252: força a ficha que sai depois do cronômetro (só neste build).
            PrintQueueRepository.cronometroSoDepuracaoMs = intent.getLongExtra("cronometro", 0L)
            Log.i(TAG, "cronometro = ${PrintQueueRepository.cronometroSoDepuracaoMs} ms")
            finish()
            return
        }
        if (intent?.hasExtra("prazo_desenho") == true) {
            // OS-295: prazo curto do desenho da ficha (só neste build), para forçar a
            // falha e ver o job virar `failed [outro]` sem o app cair. -1 volta ao normal.
            val prazo = intent.getLongExtra("prazo_desenho", -1L)
            DesenhoDaFicha.prazoSoDepuracaoS = prazo.takeIf { it >= 0 }
            Log.i(TAG, "prazo do desenho = ${DesenhoDaFicha.prazoSoDepuracaoS ?: DesenhoDaFicha.PRAZO_S} s")
            mostrar("Prazo do desenho: ${DesenhoDaFicha.prazoSoDepuracaoS ?: DesenhoDaFicha.PRAZO_S} s")
            finish()
            return
        }
        if (intent?.hasExtra("atraso_busca") == true) {
            // OS-252: imita a busca da fila lenta da rede do evento (só neste build).
            PrintQueueRepository.atrasoDaBuscaSoDepuracaoMs = intent.getLongExtra("atraso_busca", 0L)
            Log.i(TAG, "atraso da busca = ${PrintQueueRepository.atrasoDaBuscaSoDepuracaoMs} ms")
            mostrar("Atraso da busca: ${PrintQueueRepository.atrasoDaBuscaSoDepuracaoMs} ms")
            finish()
            return
        }
        val nome = intent?.getStringExtra("arquivo") ?: return
        val intervalo = intent.getLongExtra("intervalo", 0L)
        val app = applicationContext
        mostrar("Imprimindo $nome")
        executor.execute { rodar(app, nome, intervalo) }
    }

    private fun mostrar(linha: String) {
        runOnUiThread { texto.text = "Bancada de impressão (OS-250)\n\n$linha" }
    }

    private fun rodar(context: Context, nome: String, intervalo: Long) {
        val arquivo = File(context.getExternalFilesDir(null), nome)
        if (nome.startsWith("regua")) { regua(context, arquivo); return }
        if (nome.startsWith("mapa")) { mapas(context, arquivo, intervalo); return }
        val jobs = try {
            val lista = JSONArray(arquivo.readText())
            (0 until lista.length()).map { lerJobDeImpressao(lista.getJSONObject(it)) }
        } catch (e: Exception) {
            Log.e(TAG, "não li $arquivo: ${e.message}")
            return
        }
        val impressora = impressoraPronta(context) ?: return
        Log.i(TAG, "RODADA $nome | ${jobs.size} jobs | intervalo=${intervalo}ms")
        val inicioRodada = System.currentTimeMillis()
        jobs.forEachIndexed { i, job ->
            val inicio = System.currentTimeMillis()
            var resultado = "?"
            val trava = Object()
            var acabou = false
            if (job.type == "teste_area_tecnica") impressora.printTestReceipt(
                onSuccess = { resultado = "printed"; synchronized(trava) { acabou = true; trava.notifyAll() } },
                onError = { erro -> resultado = "failed: $erro"; synchronized(trava) { acabou = true; trava.notifyAll() } }
            ) else impressora.printReceiptJob(
                job = job,
                onSuccess = { resultado = "printed" ; synchronized(trava) { acabou = true; trava.notifyAll() } },
                onError = { erro -> resultado = "failed: $erro"; synchronized(trava) { acabou = true; trava.notifyAll() } }
            )
            synchronized(trava) { while (!acabou) trava.wait(1000) }
            val ms = System.currentTimeMillis() - inicio
            val fichas = job.payload?.unit_tickets?.size ?: 0
            Log.i(TAG, "JOB ${i + 1}/${jobs.size} | tipo=${job.type} | fichas=$fichas | ${ms}ms | $resultado")
            if (intervalo > 0 && i < jobs.lastIndex) Thread.sleep(intervalo)
        }
        val total = System.currentTimeMillis() - inicioRodada
        Log.i(TAG, "FIM $nome | ${total}ms")
        mostrar("Terminou $nome em ${total / 1000.0} s")
    }

    /**
     * OS-401: os papéis do check-in com o mapa, em RAJADA, como a família que toca
     * "Sim, próximo" sem esperar: o pedido k nasce em `inicio + k × intervalo` (padrão
     * 0 = todos de uma vez; `--el intervalo 1500` = um toque a cada 1,5 s), e cada papel
     * só começa quando o anterior saiu, como no `printExecutor` do app. Mede cada papel
     * e a família inteira, do 1º pedido ao último papel cortado (alvo da ficha: 8 s).
     */
    private fun mapas(context: Context, arquivo: File, intervalo: Long) {
        val pedidos = try {
            val lista = JSONArray(arquivo.readText())
            (0 until lista.length()).map { LeituraDoMapa.ler(lista.getJSONObject(it).toString()) }
        } catch (e: Exception) {
            Log.e(TAG, "não li $arquivo: ${e.message}")
            return
        }
        val impressora = impressoraPronta(context) ?: return
        Log.i(TAG, "RODADA ${arquivo.name} | ${pedidos.size} mapas | um toque a cada ${intervalo}ms")
        val inicioRodada = SystemClock.elapsedRealtime()
        pedidos.forEachIndexed { i, mapa ->
            val pedidoEm = inicioRodada + i * intervalo
            val falta = pedidoEm - SystemClock.elapsedRealtime()
            if (falta > 0) Thread.sleep(falta)
            val inicio = SystemClock.elapsedRealtime()
            var resultado = "?"
            val trava = Object()
            var acabou = false
            impressora.imprimirMapaDoCheckin(
                mapa = mapa,
                pedidoEmMs = pedidoEm,
                onSuccess = { resultado = "printed"; synchronized(trava) { acabou = true; trava.notifyAll() } },
                onError = { erro -> resultado = "failed: $erro"; synchronized(trava) { acabou = true; trava.notifyAll() } }
            )
            synchronized(trava) { while (!acabou) trava.wait(1000) }
            val agora = SystemClock.elapsedRealtime()
            Log.i(TAG, "MAPA ${i + 1}/${pedidos.size} | porta=${mapa.desenho.porta} | papel ${agora - inicio}ms | desde o pedido ${agora - pedidoEm}ms | $resultado")
        }
        val total = SystemClock.elapsedRealtime() - inicioRodada
        Log.i(TAG, "FIM ${arquivo.name} | ${total}ms (do 1º pedido ao último papel)")
        mostrar("Terminou ${arquivo.name} em ${total / 1000.0} s")
    }

    /**
     * Calibração do corte: cada tira é uma régua numerada (8 pontos = 1 mm na largura
     * de 384 pontos), seguida de N linhas de avanço e do corte. Na foto se lê onde a
     * lâmina cortou: dá a distância cabeça-lâmina e quanto anda uma linha de avanço.
     * Arquivo: {"avancos":[0,1,2,4,0], "mm":50}
     */
    private fun regua(context: Context, arquivo: File) {
        val cfg = org.json.JSONObject(arquivo.readText())
        val avancos = cfg.getJSONArray("avancos")
        val mm = cfg.optInt("mm", 50)
        val gerente = impressoraPronta(context) ?: return
        val printer = PrinterManager::class.java.getDeclaredField("printer")
            .apply { isAccessible = true }.get(gerente) as br.com.gertec.easylayer.printer.Printer
        val fila = FilaDaImpressora.ler(printer)
        for (i in 0 until avancos.length()) {
            val f = avancos.getInt(i)
            val inicio = System.currentTimeMillis()
            printer.printHtml(context, htmlRegua("R${i + 1}  avanco=$f", mm))
            if (f > 0) printer.scrollPaper(f)
            printer.cutPaper(br.com.gertec.easylayer.printer.CutType.PAPER_PARTIAL_CUT)
            val limite = System.currentTimeMillis() + 20_000
            while (fila != null && !fila.terminou() && System.currentTimeMillis() < limite) Thread.sleep(50)
            Log.i(TAG, "REGUA R${i + 1} avanco=$f | ${System.currentTimeMillis() - inicio}ms")
        }
        Log.i(TAG, "FIM ${arquivo.name}")
        mostrar("Terminou a régua")
    }

    private fun htmlRegua(titulo: String, mm: Int): String {
        val linhas = StringBuilder()
        for (m in 0..mm) {
            val largura = if (m % 5 == 0) 150 else 60
            val numero = if (m % 5 == 0) "<span style=\"position:absolute; left:160px; top:-11px; font-size:20px; font-weight:bold;\">$m</span>" +
                "<span style=\"position:absolute; right:160px; top:-11px; font-size:20px; font-weight:bold;\">$m</span>" else ""
            linhas.append("<div style=\"position:absolute; top:${m * 8}px; left:0; width:384px; height:2px;\">" +
                "<div style=\"position:absolute; left:0; width:${largura}px; height:2px; background:#000;\"></div>" +
                "<div style=\"position:absolute; right:0; width:${largura}px; height:2px; background:#000;\"></div>$numero</div>")
        }
        return "<html><body style=\"margin:0; padding:0; width:384px;\">" +
            "<div style=\"font-family:monospace; font-size:22px; font-weight:bold; text-align:center; height:30px;\">$titulo</div>" +
            "<div style=\"position:relative; height:${mm * 8 + 2}px;\">$linhas</div></body></html>"
    }

    private fun impressoraPronta(context: Context): PrinterManager? {
        impressora?.let { return it }
        val nova = PrinterManager(context)
        var erro: String? = null
        nova.initialize(onReady = {}, onError = { erro = it })
        if (erro != null) {
            Log.e(TAG, "impressora não iniciou: $erro")
            return null
        }
        impressora = nova
        return nova
    }

    companion object {
        private const val TAG = "BANCADA"
        private val executor = Executors.newSingleThreadExecutor()
        @Volatile private var impressora: PrinterManager? = null
    }
}
