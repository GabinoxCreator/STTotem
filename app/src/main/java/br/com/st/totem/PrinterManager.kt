package br.com.st.totem

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import br.com.gertec.easylayer.html2bitmap.Html2Bitmap
import br.com.gertec.easylayer.html2bitmap.Html2BitmapConfigurator
import br.com.gertec.easylayer.html2bitmap.content.WebViewContent
import br.com.gertec.easylayer.printer.Alignment
import br.com.gertec.easylayer.printer.CutType
import br.com.gertec.easylayer.printer.PrintConfig
import br.com.gertec.easylayer.printer.Printer
import br.com.gertec.easylayer.printer.PrinterError
import br.com.gertec.easylayer.printer.PrinterErrorCode
import br.com.gertec.easylayer.utils.Status
import br.com.gertec.easylayer.zxing.google.zxingcore.BarcodeFormat
import br.com.gertec.easylayer.zxing.google.zxingcore.EncodeHintType
import br.com.gertec.easylayer.zxing.google.zxingcore.qrcode.QRCodeWriter
import okhttp3.OkHttpClient
import okhttp3.Request

class PrinterManager(
    private val context: Context
) {

    private var printer: Printer? = null

    /**
     * OS-401 (revisão 2): quando o último papel SAIU de verdade (fila vazia e corte
     * feito, `confirmarFicha`), em `SystemClock.elapsedRealtime()`. É daqui que conta a
     * espera do próximo mapa da mesma família ([PrazoDoMapa]).
     */
    @Volatile
    internal var ultimoPapelSaiuEmMs: Long = 0L

    // OS-161: quem diz que a ficha saiu é a impressora (Printer.Listener), não o
    // getStatus(). Ver ConfirmacaoImpressora.
    private val confirmacao = ConfirmacaoImpressora()
    // Uma ficha: imprimir + cortar (o desenho do HTML já ficou pronto ANTES, ver
    // DesenhoDaFicha, OS-295). Folga larga de propósito: falhar cedo demais gera
    // reimpressão de ficha que saiu. No SK-210 a fila esvazia uns 2 s depois do corte
    // mandado (ingresso, uns 5 s).
    private val confirmacaoPrazoMs = 25_000L

    // OS-295: o app desenha o HTML ele mesmo, com prazo e olhando o resultado, em vez
    // do printHtml da EasyLayer (que derruba o app quando o desenho passa de 5 s).
    private val desenhoDaFicha = DesenhoDaFicha<Bitmap>(
        desenhista = { html, prazoS -> desenharComAGertec(html, prazoS) },
        noFioPrincipal = { Looper.myLooper() == Looper.getMainLooper() },
        // Só no build de depuração (bancada .teste): prazo curto para forçar a falha
        // do desenho e provar que ela vira `failed [outro]` sem derrubar o app.
        prazoS = {
            DesenhoDaFicha.prazoSoDepuracaoS?.takeIf { BuildConfig.DEBUG } ?: DesenhoDaFicha.PRAZO_S
        }
    )
    // MUDANÇA: cliente HTTP para baixar a logo
    private val httpClient = OkHttpClient()

    private val readyPollIntervalMs = 120L
    private val readyPollTimeoutMs = 12_000L

    // OS-250 (medido no TT-0037 com régua impressa, 21/10/2026): o corte da impressora
    // já empurra o papel até a lâmina antes de cortar, e cada linha de scrollPaper é uma
    // linha de texto em branco (~6 mm). As 3 linhas antes do corte e a 1 depois eram
    // ~24 mm de papel jogado fora por ficha (e ~45 mm no comprovante), e as esperas fixas
    // entre um passo e outro somavam ~1,3 s por ficha sem proteger nada: quem diz que a
    // ficha saiu é a fila vazia (confirmarFicha). Os ~15 mm em branco no topo de cada
    // ficha são a distância entre a cabeça e a lâmina: físicos, não saem.
    // No lugar do avanço, 3 mm de folga no fim do desenho (8 pontos = 1 mm) para a lâmina
    // não raspar a última linha (sem folga ela raspou, R5 da régua).
    private val folgaAntesDoCorteHtml = "<div style=\"height:24px;\"></div>"

    // OS-250: a logo era baixada de novo a cada ficha (~1,2 s no Wi-Fi de casa, mais na
    // rede do evento). Fica guardada por URL; 30 min para pegar a troca de logo do cliente
    // no mesmo endereço sem reabrir o app.
    private val logosGuardadas = object : LinkedHashMap<String, Pair<String, Long>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, Long>>?) = size > 8
    }
    private val logoValidadeMs = 30 * 60_000L

    // QR do ingresso: gerado como BITMAP em px fixos e impresso como imagem centralizada,
    // pra ocupar quase toda a largura do papel (~384px na SK210). Gerar o bitmap no MESMO
    // px do PrintConfig garante escala 1:1 (sem reamostragem → módulos nítidos no térmico).
    private val ingressoQrSizePx = 348

    fun initialize(
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            printer = Printer.getInstance(context, object : Printer.Listener {
                override fun onPrinterError(error: PrinterError) {
                    val message = mapPrinterError(error)
                    Log.e("PrinterManager", "Erro na impressora: $message | pedido=${error.requestId} | causa=${error.cause}")
                    // Antes este erro só ia para o logcat e a ficha seguia como impressa.
                    confirmacao.aoFalhar(error.requestId, error.cause ?: message)
                    onError(message)
                }

                // O número que chega aqui é o do PEDIDO que a impressora terminou
                // (o mesmo devolvido por printHtml/printImage/scrollPaper/cutPaper).
                override fun onPrinterSuccessful(status: Int) {
                    Log.d("PrinterManager", "Impressora confirmou o pedido $status")
                    confirmacao.aoConfirmar(status)
                }
            })

            onReady()
        } catch (e: Exception) {
            Log.e("PrinterManager", "Falha ao inicializar impressora", e)
            onError("Falha ao inicializar impressora: ${e.message}")
        }
    }

    fun getPrinterStatusLabel(): String {
        return try {
            when (printer?.status) {
                Status.OK -> "OK"
                Status.OUT_OF_PAPER -> "Sem papel"
                Status.OVERHEAT -> "Superaquecida"
                Status.UNKNOWN_ERROR -> "Erro desconhecido"
                null -> "Impressora nao inicializada"
                else -> "Status nao mapeado"
            }
        } catch (e: Exception) {
            "Falha ao consultar status: ${e.message}"
        }
    }

    /**
     * OS-386: a home pergunta, pela ponte (`AndroidBridge.getPrinterStatus`), se a
     * impressora tem papel: "ok", "sem_papel", "erro" (outro estado: tampa, calor,
     * ocupada) ou "desconhecido" (impressora não iniciou ou a leitura falhou). Só lê.
     */
    fun papelDaImpressora(): String = try {
        when (printer?.status) {
            Status.OK -> "ok"
            Status.OUT_OF_PAPER -> "sem_papel"
            null -> "desconhecido"
            else -> "erro"
        }
    } catch (e: Exception) {
        "desconhecido"
    }

    fun printTestReceipt(
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            val printerInstance = requirePrinterInitialized(onError) ?: return
            waitUntilPrinterReady(printerInstance, "antes_print_test")

            val html = """
                <html>
                <body style="font-family: monospace; width: 100%; margin: 0; padding: 0;">
                    <div style="text-align: center;">
                        <h2 style="margin: 5px 0;">ST Totem</h2>
                        <h3 style="margin: 5px 0;">Teste de Impressao</h3>
                    </div>
                    <hr style="border: none; border-top: 1px dashed #000; margin: 10px 0;">
                    <p style="margin: 5px 0;">Data/Hora: 27/03/2026 09:30</p>
                    <p style="margin: 5px 0;">Totem: SK210</p>
                    <hr style="border: none; border-top: 1px dashed #000; margin: 10px 0;">
                    <div style="display: flex; justify-content: space-between;">
                        <span>1x Produto Teste</span>
                        <span>R$ 10,00</span>
                    </div>
                    <div style="display: flex; justify-content: space-between;">
                        <span>2x Agua</span>
                        <span>R$ 4,00</span>
                    </div>
                    <hr style="border: none; border-top: 1px dashed #000; margin: 10px 0;">
                    <div style="display: flex; justify-content: space-between; font-weight: bold;">
                        <span>TOTAL</span>
                        <span>R$ 14,00</span>
                    </div>
                    <hr style="border: none; border-top: 1px dashed #000; margin: 10px 0;">
                    <div style="text-align: center;">
                        <p style="margin: 5px 0;">Pagamento aprovado</p>
                        <p style="margin: 5px 0;">Obrigado!</p>
                    </div>
                    $folgaAntesDoCorteHtml
                </body>
                </html>
            """.trimIndent()

            Log.d("PRINT_DEBUG", "printTestReceipt -> HTML size=${html.length}")

            imprimirHtml(printerInstance, html, "teste de impressão")

            printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
            waitUntilPrinterReady(printerInstance, "apos_cut_test")

            onSuccess()
        } catch (e: Exception) {
            Log.e("PrinterManager", "Falha ao imprimir teste", e)
            onError("Falha ao imprimir teste: ${e.message}")
        }
    }

    fun printReceiptJob(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        // OS-386: avisado a cada papel que a impressora confirmou (número, total do trabalho).
        aoSairPapel: (numero: Int, total: Int) -> Unit = { _, _ -> }
    ) {
        // Um trabalho por vez (printExecutor tem uma thread só): o que a impressora
        // confirmar ou recusar daqui até o fim é deste trabalho.
        confirmacao.abrir()
        // Contar os papéis nunca pode impedir a impressão.
        val aviso = try { AvisoDePapel(PapeisDoTrabalho.de(job), aoSairPapel) } catch (_: Exception) { null }
        val concluir: () -> Unit = {
            confirmacao.fechar()
            onSuccess()
        }
        val falhar: (String) -> Unit = { erro ->
            confirmacao.fechar()
            onError(erro)
        }
        try {
            val payload = job.payload
            val jobType = normalizeNullable(job.type)?.lowercase()
            val topLevelPrintMode = normalizeNullable(job.print_mode)?.lowercase()
            val payloadPrintMode = normalizeNullable(payload?.print_mode)?.lowercase()
            val effectivePrintMode = payloadPrintMode ?: topLevelPrintMode
            val forceConsolidatedReceipt =
                job.force_consolidated_receipt ?: payload?.force_consolidated_receipt ?: false

            val tickets = payload?.unit_tickets.orEmpty()
            val hasTickets = tickets.isNotEmpty()
            val hasItems = payload?.items?.isNotEmpty() == true
            val shouldPrintCustomerReceipt = payload?.print_customer_receipt ?: true

            Log.d(
                "PRINT_DEBUG",
                "printReceiptJob chamado | jobId=${job.id} | type=$jobType | topLevelPrintMode=$topLevelPrintMode | payloadPrintMode=$payloadPrintMode | effectivePrintMode=$effectivePrintMode | forceConsolidatedReceipt=$forceConsolidatedReceipt | hasTickets=$hasTickets | hasItems=$hasItems | shouldPrintCustomerReceipt=$shouldPrintCustomerReceipt | ticketCount=${tickets.size} | items=${payload?.items?.size ?: 0}"
            )

            when {
                jobType == "receipt" -> {
                    Log.d("PRINT_DEBUG", "Roteando para printSummaryReceipt() por type=receipt")
                    printSummaryReceipt(job, concluir, falhar, aviso)
                }

                jobType == "ticket" -> {
                    Log.d("PRINT_DEBUG", "Roteando para printStyledTicket()")
                    printStyledTicket(job, concluir, falhar, aviso)
                }

                jobType == "ingresso" -> {
                    Log.d("PRINT_DEBUG", "Roteando para printIngresso()")
                    printIngresso(job, concluir, falhar, aviso)
                }

                jobType == "bingo_card" -> {
                    Log.d("PRINT_DEBUG", "Roteando para printBingoCard()")
                    printBingoCard(job, concluir, falhar, aviso)
                }

                hasTickets && shouldPrintCustomerReceipt -> {
                    Log.d("PRINT_DEBUG", "Roteando para printSummaryPlusTickets()")
                    printSummaryPlusTickets(job, concluir, falhar, aviso)
                }

                hasTickets && !shouldPrintCustomerReceipt -> {
                    Log.d("PRINT_DEBUG", "Roteando para printVoucherTickets()")
                    printVoucherTickets(job, concluir, falhar, aviso)
                }

                forceConsolidatedReceipt || effectivePrintMode == "consolidated" || hasItems -> {
                    Log.d("PRINT_DEBUG", "Roteando para printSummaryReceipt() por modo/items")
                    printSummaryReceipt(job, concluir, falhar, aviso)
                }

                else -> {
                    Log.d("PRINT_DEBUG", "Fallback para printSummaryReceipt()")
                    printSummaryReceipt(job, concluir, falhar, aviso)
                }
            }
        } catch (e: Exception) {
            Log.e("STTotem", "Falha ao rotear job ${job.id}", e)
            falhar("Falha ao processar job: ${e.message}")
        }
    }

    fun printVoucherTickets(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        aviso: AvisoDePapel? = null
    ) {
        try {
            val printerInstance = requirePrinterInitialized(onError) ?: return
            val payload = job.payload
            val tickets = payload?.unit_tickets.orEmpty()

            if (tickets.isEmpty()) {
                Log.d("PRINT_DEBUG", "printVoucherTickets() sem unit_tickets -> sucesso sem impressao")
                onSuccess()
                return
            }

            val brandName = cleanNullableText(payload?.brand_name, "ST Totem")
            val consumerDoc = cleanNullableText(payload?.consumer_doc, "-")
            val shortCode = normalizeNullable(payload?.short_order_code)
                ?: PrinterUtils.formatShortCode(normalizeNullable(payload?.order_id) ?: job.order_id)
            val date = PrinterUtils.formatDate(
                normalizeNullable(payload?.created_at) ?: job.created_at
            )
            // MUDANÇA: baixar logo uma vez antes do loop
            val logoDataUri = normalizeNullable(payload?.brand_logo_url)?.let { loadLogoAsDataUri(it) }
            Log.d("PRINT_DEBUG", "printVoucherTickets() -> quantidade=${tickets.size} | hasLogo=${logoDataUri != null}")

            tickets.forEachIndexed { index, ticket ->
                val ticketNumber = index + 1
                val inicioFicha = System.currentTimeMillis()

                waitUntilPrinterReady(printerInstance, "antes_do_voucher_$ticketNumber")

                val html = buildStyledVoucherHtml(
                    title = "VALE COMPRA",
                    shortCode = shortCode,
                    badge = "VALE UM",
                    itemName = cleanNullableText(ticket.item_name, "Item"),
                    unitLabel = "UNIDADE ${ticket.unit_number ?: 1}/${ticket.total_units ?: 1}",
                    consumerDoc = consumerDoc,
                    brandName = brandName,
                    logoDataUri = logoDataUri,
                    date = date,
                    addonLines = ticket.addon_lines ?: emptyList(),
                    partnerFooter = ticket.partner_footer,
                    pickupCode = cleanNullableText(payload?.pickup_code, "")
                )

                Log.d(
                    "PRINT_DEBUG",
                    "Imprimindo voucher $ticketNumber/${tickets.size} | item=${ticket.item_name} | unidade=${ticket.unit_number}/${ticket.total_units} | htmlSize=${html.length}"
                )

                // OS-295: desenho e corte vão para a fila em seguida, sem espera no meio
                // (a impressora conferida OK só antes, em "antes_do_voucher").
                imprimirHtml(printerInstance, html, "voucher $ticketNumber/${tickets.size}")
                printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
                confirmarFicha(printerInstance, "voucher $ticketNumber/${tickets.size}")
                aviso?.saiuUm()
                Log.d("PRINT_DEBUG", "Ficha $ticketNumber/${tickets.size} em ${System.currentTimeMillis() - inicioFicha} ms")
            }

            onSuccess()
        } catch (e: Exception) {
            Log.e("STTotem", "Falha ao imprimir vouchers", e)
            onError("Falha ao imprimir vouchers: ${e.message}")
        }
    }

    fun printSummaryReceipt(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        aviso: AvisoDePapel? = null
    ) {
        try {
            val printerInstance = requirePrinterInitialized(onError) ?: return
            val payload = job.payload

            waitUntilPrinterReady(printerInstance, "antes_do_resumo")

            val html = buildSummaryOnlyHtml(
                payload = payload,
                fallbackOrderId = job.order_id,
                fallbackCreatedAt = job.created_at
            )

            Log.d("PRINT_DEBUG", "printSummaryReceipt() -> HTML size=${html.length}")

            imprimirHtml(printerInstance, html, "resumo")
            printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
            confirmarFicha(printerInstance, "resumo")
            aviso?.saiuUm()

            onSuccess()
        } catch (e: Exception) {
            Log.e("STTotem", "Falha ao imprimir resumo", e)
            onError("Falha ao imprimir resumo: ${e.message}")
        }
    }

    fun printSummaryPlusTickets(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        aviso: AvisoDePapel? = null
    ) {
        printVoucherTickets(
            job = job,
            onSuccess = {
                printSummaryReceipt(
                    job = job,
                    onSuccess = onSuccess,
                    onError = onError,
                    aviso = aviso
                )
            },
            onError = onError,
            aviso = aviso
        )
    }

    private fun printStyledTicket(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        aviso: AvisoDePapel? = null
    ) {
        try {
            val printerInstance = requirePrinterInitialized(onError) ?: return
            val payload = job.payload

            waitUntilPrinterReady(printerInstance, "antes_ticket_estilizado")

            val brandName = cleanNullableText(payload?.brand_name, "ST Totem")
            val consumerDoc = cleanNullableText(payload?.consumer_doc, "-")
            // MUDANÇA: baixar logo
            val logoDataUri = normalizeNullable(payload?.brand_logo_url)?.let { loadLogoAsDataUri(it) }

            val shortCode = normalizeNullable(payload?.short_order_code)
                ?: PrinterUtils.formatShortCode(normalizeNullable(payload?.order_id) ?: job.order_id)

            val itemName = cleanNullableText(payload?.item_name, "Item")
            val unitNumber = payload?.unit_number ?: 1
            val totalUnits = payload?.total_units ?: 1

            val date = PrinterUtils.formatDate(
                normalizeNullable(payload?.created_at) ?: job.created_at
            )

            val html = buildStyledVoucherHtml(
                title = "VALE COMPRA",
                shortCode = shortCode,
                badge = "VALE UM",
                itemName = itemName,
                unitLabel = "UNIDADE $unitNumber/$totalUnits",
                consumerDoc = consumerDoc,
                brandName = brandName,
                logoDataUri = logoDataUri,
                date = date,
                addonLines = payload?.addon_lines ?: emptyList(),
                partnerFooter = payload?.partner_footer,
                pickupCode = cleanNullableText(payload?.pickup_code, "")
            )

            Log.d("PRINT_DEBUG", "printStyledTicket() -> HTML size=${html.length} | hasLogo=${logoDataUri != null}")

            imprimirHtml(printerInstance, html, "ficha")
            printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
            confirmarFicha(printerInstance, "ficha")
            aviso?.saiuUm()

            onSuccess()
        } catch (e: Exception) {
            Log.e("STTotem", "Falha ao imprimir ticket estilizado", e)
            onError("Falha ao imprimir ticket: ${e.message}")
        }
    }

    // ===== Cartela de Bingo (job type "bingo_card") =====
    // RODADA N no topo, os 5 números GRANDES em disposição 2-1-2, rodapé pequeno
    // PEDIDO/CARTELA. Sem QR. (REIMPRESSÃO) quando reprint=true.
    private fun printBingoCard(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        aviso: AvisoDePapel? = null
    ) {
        try {
            val printerInstance = requirePrinterInitialized(onError) ?: return
            val payload = job.payload

            waitUntilPrinterReady(printerInstance, "antes_bingo")

            val brandName = cleanNullableText(payload?.brand_name, "ST Totem")
            val logoDataUri = normalizeNullable(payload?.brand_logo_url)?.let { loadLogoAsDataUri(it) }
            val roundNumber = payload?.round_number ?: 0
            val cardNumber = payload?.card_number ?: 0
            val numbers = payload?.numbers ?: emptyList()
            val shortCode = normalizeNullable(payload?.short_order_code)
                ?: PrinterUtils.formatShortCode(normalizeNullable(payload?.order_id) ?: job.order_id)
            val isReprint = payload?.reprint == true

            val html = buildBingoCardHtml(brandName, logoDataUri, roundNumber, cardNumber, numbers, shortCode, isReprint)

            Log.d("PRINT_DEBUG", "printBingoCard() -> rodada=$roundNumber cartela=$cardNumber nums=${numbers.size} reprint=$isReprint | HTML size=${html.length}")

            imprimirHtml(printerInstance, html, "cartela de bingo")
            printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
            confirmarFicha(printerInstance, "cartela de bingo")
            aviso?.saiuUm()

            onSuccess()
        } catch (e: Exception) {
            Log.e("STTotem", "Falha ao imprimir cartela de bingo", e)
            onError("Falha ao imprimir cartela: ${e.message}")
        }
    }

    private fun buildBingoCardHtml(
        brandName: String,
        logoDataUri: String?,
        roundNumber: Int,
        cardNumber: Int,
        numbers: List<Int>,
        shortCode: String,
        reprint: Boolean
    ): String {
        val safeBrand = escapeHtml(PrinterUtils.truncate(brandName, 28))
        val safeShort = escapeHtml(shortCode)
        // 5 números em 2-1-2. Faltando algo → célula em branco (defensivo).
        fun cell(i: Int): String {
            val n = numbers.getOrNull(i)
            val txt = if (n != null) escapeHtml(n.toString()) else "&nbsp;"
            // margin horizontal generosa (18px) p/ separar bem os pares 2-_-2.
            return """<span style="display:inline-block; min-width:70px; margin:5px 18px; font-size:46px; font-weight:bold; border:3px solid #000; border-radius:12px; padding:6px 10px;">$txt</span>"""
        }
        val reprintHtml = if (reprint)
            """<div style="font-size:14px; font-weight:bold; margin-top:6px;">(REIMPRESSÃO)</div>""" else ""
        val logoOrBrand = if (!logoDataUri.isNullOrBlank())
            """<img src="$logoDataUri" style="max-width:280px; max-height:110px; width:70%;" />"""
        else """<span style="font-weight:bold; font-size:18px;">$safeBrand</span>"""

        return """
            <html>
            <body style="font-family: monospace; margin:0; padding:0; text-align:center;">
                <div style="border:3px solid #000; padding:10px; margin:0;">
                    <div style="background:#000; color:#fff; font-weight:bold; font-size:26px; padding:8px 0; margin-bottom:10px;">
                        RODADA $roundNumber
                    </div>
                    <div style="margin:8px 0 4px 0;">${cell(0)}${cell(1)}</div>
                    <div style="margin:4px 0;">${cell(2)}</div>
                    <div style="margin:4px 0 10px 0;">${cell(3)}${cell(4)}</div>
                    <hr style="border:none; border-top:1px dashed #000; margin:8px 0;">
                    <div style="margin:6px 0;">$logoOrBrand</div>
                    <div style="font-size:13px; margin-top:6px;">PEDIDO $safeShort &middot; CARTELA $cardNumber</div>
                    $reprintHtml
                </div>
                $folgaAntesDoCorteHtml
            </body>
            </html>
        """.trimIndent()
    }

    // ===== Ingresso de evento (Bloco 2) =====
    // Para CADA ingresso, de cima pra baixo:
    //   1) HTML: NOME DO EVENTO (grande) + DATA + LOCAL + código curto legível.
    //   2) QR GRANDE — BITMAP em px fixos (ingressoQrSizePx) do qr_payload CRU, impresso
    //      como imagem centralizada (printImage) → ocupa quase a largura do papel e fica
    //      nítido (módulos inteiros, sem anti-aliasing). Conteúdo do QR NÃO muda.
    //   3) HTML: instrução no rodapé + logo FestPag embarcada.
    private fun printIngresso(
        job: PrintJob,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        aviso: AvisoDePapel? = null
    ) {
        try {
            val printerInstance = requirePrinterInitialized(onError) ?: return
            val payload = job.payload

            // Unifica: lista `ingressos` OU o ingresso único (campos no topo do payload).
            val source = if (payload?.ingressos?.isNotEmpty() == true) {
                payload.ingressos
            } else {
                listOf(
                    IngressoTicket(
                        event_name = payload?.event_name,
                        lot_name = payload?.lot_name,
                        ticket_code = payload?.ticket_code,
                        qr_payload = payload?.qr_payload,
                        event_date = payload?.event_date,
                        event_location = payload?.event_location
                    )
                )
            }
            // Sem qr_payload não há o que escanear — descarta esses.
            val ingressos = source.filter { !it.qr_payload.isNullOrBlank() }

            if (ingressos.isEmpty()) {
                Log.w("PRINT_DEBUG", "printIngresso() sem qr_payload -> nada a imprimir")
                onError("Ingresso sem qr_payload")
                return
            }

            // Logo FestPag embarcada (res/drawable), decodificada uma vez. Sai NO RODAPÉ,
            // depois do QR — não usa mais a brand_logo_url do evento.
            val festpagLogoUri = loadDrawableAsDataUri(R.drawable.festpag_print_logo)

            Log.d("PRINT_DEBUG", "printIngresso() -> quantidade=${ingressos.size} | festpagLogo=${festpagLogoUri != null}")

            ingressos.forEachIndexed { index, ing ->
                val n = index + 1
                waitUntilPrinterReady(printerInstance, "antes_ingresso_$n")

                // 1) Cabeçalho: NOME DO EVENTO + DATA + LOCAL + CÓDIGO CURTO (8 chars).
                //    event_date vem JÁ formatada do totem-web → imprime verbatim (só sanitiza).
                //    event_location = "venue - city". Ambos omitidos no layout se ausentes.
                val shortCode = (ing.ticket_code ?: "").take(8).uppercase()
                val eventDate = normalizeNullable(ing.event_date ?: payload?.event_date)
                    ?.let { PrinterUtils.sanitizeText(it) }
                val eventLocation = normalizeNullable(ing.event_location ?: payload?.event_location)
                    ?.let { PrinterUtils.sanitizeText(it) }
                val html = buildIngressoHtml(
                    eventName = cleanNullableText(ing.event_name ?: payload?.event_name, "Evento"),
                    eventDate = eventDate,
                    eventLocation = eventLocation,
                    shortCode = shortCode
                )
                // OS-295: os dois desenhos (cabeçalho e rodapé) ficam prontos ANTES de
                // qualquer pedaço ir para a fila. Se um deles falhar, nada deste
                // ingresso sai no papel (nem cabeçalho e QR sem corte).
                val cabecalho = desenhar(printerInstance, html, "cabeçalho do ingresso $n/${ingressos.size}")
                val rodape = desenhar(printerInstance, buildIngressoFooterHtml(festpagLogoUri), "rodapé do ingresso $n/${ingressos.size}")

                // 2) QR GRANDE como BITMAP — qr_payload CRU (ticket_code inteiro).
                //    Conteúdo inalterado (é o que a portaria valida); só o tamanho mudou.
                val qrRaw = ing.qr_payload!! // já filtrado não-nulo/não-vazio
                val qrBitmap = renderQrBitmap(qrRaw, ingressoQrSizePx)
                val qrConfig = PrintConfig(ingressoQrSizePx, ingressoQrSizePx, Alignment.CENTER)

                // A ficha inteira entra na fila em seguida (OS-206): cabeçalho, QR, rodapé
                // (instrução + logo FestPag) e corte, sem nenhuma espera no meio. A
                // impressora foi conferida OK só antes da primeira parte ("antes_ingresso").
                // Esperar entre as partes deixava a impressora começar e fechar no meio
                // da ficha, o mesmo jeito da 1.36 que cortou o ingresso no QR (TT-0040).
                enfileirarDesenho(printerInstance, cabecalho)
                printerInstance.printImage(qrConfig, qrBitmap)
                enfileirarDesenho(printerInstance, rodape)

                // 4) Corte (o rodapé já traz a folga; a impressora leva o papel até a lâmina).
                printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
                confirmarFicha(printerInstance, "ingresso $n/${ingressos.size}")
                aviso?.saiuUm()
            }

            onSuccess()
        } catch (e: Exception) {
            Log.e("STTotem", "Falha ao imprimir ingresso", e)
            onError("Falha ao imprimir ingresso: ${e.message}")
        }
    }

    // Cabeçalho do ingresso (impresso ANTES do QR):
    //   NOME DO EVENTO (topo, grande) → DATA → LOCAL → separador → CÓDIGO CURTO (8 chars).
    // Data/local vêm do totem-web e são OMITIDOS se ausentes. O código curto ficou MENOR
    // que antes (era 46px). Sem UUID longo (fica só dentro do QR) e sem logo aqui — a logo
    // FestPag + instrução saem no rodapé (buildIngressoFooterHtml), depois do QR.
    private fun buildIngressoHtml(
        eventName: String,
        eventDate: String?,
        eventLocation: String?,
        shortCode: String
    ): String {
        val safeEvent = escapeHtml(PrinterUtils.truncate(eventName, 40))
        val safeShort = escapeHtml(shortCode)

        val dateLine = if (!eventDate.isNullOrBlank()) {
            """<div style="font-size:15px; margin-top:5px;">${escapeHtml(PrinterUtils.truncate(eventDate, 32))}</div>"""
        } else {
            ""
        }
        val locationLine = if (!eventLocation.isNullOrBlank()) {
            """<div style="font-size:14px; margin-top:3px;">${escapeHtml(PrinterUtils.truncate(eventLocation, 40))}</div>"""
        } else {
            ""
        }

        return """
            <html>
            <body style="font-family: monospace; margin:0; padding:0; text-align:center;">
                <div style="font-size:28px; font-weight:bold; line-height:1.1; margin:6px 0 2px 0;">
                    $safeEvent
                </div>
                $dateLine
                $locationLine

                <hr style="border:none; border-top:1px dashed #000; margin:10px 0;">

                <div style="font-size:13px; letter-spacing:1px;">CODIGO DE ENTRADA</div>
                <div style="font-size:32px; font-weight:bold; letter-spacing:3px; margin:2px 0 4px 0;">
                    $safeShort
                </div>
            </body>
            </html>
        """.trimIndent()
    }

    // Rodapé do ingresso (impresso DEPOIS do QR): instrução centralizada (menor) + logo
    // FestPag embarcada. A logo mantém o mesmo estilo de antes (75% / max 300px, centralizada).
    private fun buildIngressoFooterHtml(logoDataUri: String?): String {
        val logoTag = if (!logoDataUri.isNullOrBlank()) {
            """<img src="$logoDataUri" style="width:75%; max-width:300px;" />"""
        } else {
            ""
        }
        return """
            <html>
            <body style="margin:0; padding:0; font-family: monospace; text-align:center;">
                <div style="font-size:13px; margin:6px 0 10px 0;">Apresente o QR Code na entrada</div>
                $logoTag
                $folgaAntesDoCorteHtml
            </body>
            </html>
        """.trimIndent()
    }

    // Gera o QR do qr_payload CRU como Bitmap P&B em px fixos, via zxing embutido no
    // EasyLayer. Cada módulo é rasterizado em pixels inteiros (BitMatrix → setPixels,
    // sem anti-aliasing) e a quiet-zone padrão é preservada — leitura confiável no térmico.
    private fun renderQrBitmap(content: String, sizePx: Int): Bitmap {
        val hints = hashMapOf<EncodeHintType, Any>(
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val offset = y * w
            for (x in 0 until w) {
                pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap
    }

    // Decodifica um drawable embarcado e devolve data URI JPEG — mesmo caminho do
    // loadLogoAsDataUri (que o html2bitmap já renderiza), mas a partir de res/drawable.
    private fun loadDrawableAsDataUri(resId: Int): String? {
        return try {
            val bitmap = BitmapFactory.decodeResource(context.resources, resId) ?: return null
            val out = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            Log.d("PRINT_DEBUG", "Logo FestPag OK | ${bitmap.width}x${bitmap.height} | b64=${b64.length}")
            "data:image/jpeg;base64,$b64"
        } catch (e: Exception) {
            Log.e("PRINT_DEBUG", "Falha ao carregar logo FestPag: ${e.message}")
            null
        }
    }

    private fun buildStyledVoucherHtml(
        title: String,
        shortCode: String,
        badge: String,
        itemName: String,
        unitLabel: String,
        consumerDoc: String,
        brandName: String,
        logoDataUri: String?,
        date: String,
        // Foodtruck (defaults preservam qualquer chamador não-atualizado e a
        // ficha de bar/ingresso: vazio/null → NADA é emitido no HTML).
        addonLines: List<String> = emptyList(),
        partnerFooter: String? = null,
        // SENHA sequencial (pickup_code). Presente → bloco grande no lugar do
        // partnerFooter (redundante no restaurante dedicado). Null/blank → ficha
        // byte a byte idêntica à atual, com partnerFooter.
        pickupCode: String? = null
    ): String {
        // ⚠️ OS-294 (26/10/2026): a ficha com a mesma cara da ficha da maquininha
        // (`buildVoucherBitmap` do STSmartPOS): cantos arredondados na moldura, na
        // faixa e no selo, letra sem serifa (a mesma Roboto que a maquininha usa),
        // tamanhos da maquininha e o nome do produto INTEIRO em até duas linhas (antes
        // era cortado em 24 letras). PENDENTE da decisão do Gabriel (texto que o
        // cliente lê): está na ficha da OS-294, "Decisões que faltam". Se ele disser
        // não, este commit sai inteiro e a ficha volta à da 1.42.
        // Conta dos tamanhos: o desenho da EasyLayer mostra a letra a 150%
        // (LETRA_DO_DESENHO) e o SK-210 tem densidade 160 (1 px do HTML = 1 ponto do
        // papel), então letra da maquininha / 1,5 = letra aqui. Caixas e bordas não
        // são ampliadas: valem em pontos, iguais aos da maquininha.
        val safeTitle = escapeHtml(PrinterUtils.truncate(title, 24))
        val safeShortCode = escapeHtml(shortCode)
        val safeBadge = escapeHtml(PrinterUtils.truncate(badge, 16))
        val safeUnitLabel = escapeHtml(unitLabel)
        val safeDate = escapeHtml(date)

        // Nome e marca encaixados como na maquininha (OS-199): uma linha diminuindo a
        // letra, depois duas linhas quebradas por palavra; nunca cortado. Mede com a
        // mesma letra (Roboto negrito) em pontos do papel e escreve em px do HTML.
        val nome = encaixarNaFicha(itemName, NOME_MAIOR, NOME_MENOR_NUMA_LINHA, NOME_MENOR, 2)
        val nomeHtml = linhasHtml(nome)
        val marca = encaixarNaFicha(brandName, MARCA_MAIOR, MARCA_MAIOR, MARCA_MENOR, 1)

        // Linhas de adicional (foodtruck): trio sanitize→truncate→escape por linha
        // (truncate já passa por sanitizeText). Lista vazia → string vazia.
        val addonLinesHtml = addonLines
            .map { escapeHtml(PrinterUtils.truncate(it, 28)) }
            .filter { it.isNotBlank() }
            .joinToString("") { safeLine ->
                """<div style="font-size:17px; font-weight:bold; margin:0 0 2px 0;">$safeLine</div>"""
            }

        // SENHA em destaque (40px — supera o nome do produto): rótulo + número.
        val pickupHtml = pickupCode
            ?.let { PrinterUtils.truncate(it, 8) }
            ?.takeIf { it.isNotBlank() }
            ?.let {
                """<div style="margin:6px 0 4px 0;"><div style="font-size:16px; font-weight:bold; letter-spacing:3px;">SENHA</div><div style="font-size:40px; font-weight:bold; line-height:1.05;">${escapeHtml(it)}</div></div>"""
            } ?: ""

        // Rodapé por parceiro (foodtruck): null/blank → string vazia (bar intocado).
        // Suprimido quando há SENHA — no restaurante dedicado o rodapé é redundante.
        val partnerFooterHtml = if (pickupHtml.isNotEmpty()) "" else partnerFooter
            ?.let { PrinterUtils.truncate(it, 30) }
            ?.takeIf { it.isNotBlank() }
            ?.let { """<div style="font-size:13px; font-weight:bold; margin:4px 0 2px 0;">${escapeHtml(it)}</div>""" }
            ?: ""

        // Logo se disponível (a maquininha não recebe logo), senão o nome da marca,
        // como na maquininha.
        val logoOrBrand = if (!logoDataUri.isNullOrBlank()) {
            """<img src="$logoDataUri" style="max-width:300px; max-height:130px; width:80%;" />"""
        } else {
            """<div style="font-weight:bold; font-size:${pxDoHtml(marca.tamanho)}px; line-height:1.18;">${linhasHtml(marca)}</div>"""
        }

        return """
            <html>
            <body style="font-family: sans-serif; margin:0; padding:0; text-align:center;">
                <div style="border:3px solid #000; border-radius:14px; padding:3px; margin:0 3px;">

                    <div style="background:#000; color:#fff; font-weight:bold; font-size:19px; padding:8px 0; border-radius:10px 10px 0 0; margin-bottom:8px;">
                        $safeTitle
                    </div>

                    <div style="font-size:20px; font-weight:bold; margin:4px 0 6px 0;">
                        #$safeShortCode
                    </div>

                    <div style="display:inline-block; background:#000; color:#fff; font-weight:bold; font-size:12px; padding:3px 14px; border-radius:6px; margin-bottom:8px;">
                        $safeBadge
                    </div>

                    <div style="font-size:${pxDoHtml(nome.tamanho)}px; font-weight:bold; line-height:1.18; margin:6px 0 4px 0;">
                        $nomeHtml
                    </div>$addonLinesHtml

                    <div style="font-size:19px; font-weight:bold; margin:4px 0 10px 0;">
                        $safeUnitLabel
                    </div>

                    <div style="border-top:2px dashed #000; margin:6px 14px 10px 14px;"></div>$pickupHtml$partnerFooterHtml

                    <div style="margin:6px 0 6px 0; text-align:center;">
                        $logoOrBrand
                    </div>

                    <div style="font-size:12px; margin-top:8px; margin-bottom:4px;">
                        $safeDate
                    </div>
                </div>
                $folgaAntesDoCorteHtml
            </body>
            </html>
        """.trimIndent()
    }

    // OS-294: mede como a maquininha mede (Paint, Roboto negrito, em pontos do papel).
    private val reguaDaFicha by lazy {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        }
    }

    private fun encaixarNaFicha(texto: String, maior: Float, menorNumaLinha: Float, menor: Float, maxLinhas: Int): TextoEncaixado {
        // Só o printExecutor chama (uma thread): a régua pode ser uma só.
        return EncaixeDeTexto.encaixar(PrinterUtils.truncate(texto, 80), FICHA_LARGURA_UTIL, maior, menorNumaLinha, menor, maxLinhas) { t, tamanho ->
            reguaDaFicha.textSize = tamanho
            reguaDaFicha.measureText(t)
        }
    }

    private fun linhasHtml(texto: TextoEncaixado): String = texto.linhas.joinToString("<br>") { escapeHtml(it) }

    /** Letra em pontos do papel → px do HTML (o desenho amplia a letra a 150%). */
    private fun pxDoHtml(pontos: Float): String =
        String.format(java.util.Locale.US, "%.1f", pontos * 100f / LETRA_DO_DESENHO)

    // Download + conversão para JPEG antes do base64.
    // O html2bitmap.jar da Gertec nao renderiza WebP em data URI —
    // converter para JPEG garante que qualquer formato (webp/png/jpg)
    // seja exibido corretamente no printHtml.
    private fun loadLogoAsDataUri(url: String): String? {
        val agora = System.currentTimeMillis()
        synchronized(logosGuardadas) {
            logosGuardadas[url]?.let { (dataUri, guardadaEm) ->
                if (agora - guardadaEm < logoValidadeMs) return dataUri
            }
        }
        // Falha não fica guardada: a próxima ficha tenta baixar de novo.
        return baixarLogoAsDataUri(url)?.also { dataUri ->
            synchronized(logosGuardadas) { logosGuardadas[url] = dataUri to agora }
        }
    }

    private fun baixarLogoAsDataUri(url: String): String? {
        return try {
            Log.d("PRINT_DEBUG", "Baixando logo: $url")
            val request = Request.Builder().url(url).get().build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w("PRINT_DEBUG", "Logo HTTP=${response.code}")
                    return null
                }
                val bytes = response.body?.bytes() ?: return null

                // Decodifica qualquer formato (webp, png, jpg) para Bitmap
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap == null) {
                    Log.w("PRINT_DEBUG", "Logo nao decodificavel como bitmap")
                    return null
                }

                // Re-comprime como JPEG — html2bitmap suporta JPEG em data URI
                val out = java.io.ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)

                Log.d("PRINT_DEBUG", "Logo OK | original=${bitmap.width}x${bitmap.height} | jpeg b64=${b64.length} chars")
                "data:image/jpeg;base64,$b64"
            }
        } catch (e: Exception) {
            Log.e("PRINT_DEBUG", "Falha ao carregar logo: ${e.message}")
            null
        }
    }

    private fun buildSummaryOnlyHtml(
        payload: PrintPayload?,
        fallbackOrderId: String?,
        fallbackCreatedAt: String?
    ): String {
        val brandName = cleanNullableText(payload?.brand_name, "ST Totem")
        val receiptHeader = cleanNullableText(payload?.receipt_header, "Comprovante de Pedido")
        val receiptSubheader = cleanNullableText(payload?.receipt_subheader, "")
        val receiptFooter = cleanNullableText(payload?.receipt_footer, "")
        val pickupMessage = cleanNullableText(payload?.pickup_message, "Retire no balcao")
        val locationName = cleanNullableText(payload?.location_name, "")
        val consumerDoc = cleanNullableText(payload?.consumer_doc, "")

        val shortCode = normalizeNullable(payload?.short_order_code)
            ?: PrinterUtils.formatShortCode(normalizeNullable(payload?.order_id) ?: fallbackOrderId)

        val date = PrinterUtils.formatDate(
            normalizeNullable(payload?.created_at) ?: fallbackCreatedAt
        )

        val items = payload?.items ?: emptyList()
        val total = payload?.total ?: 0.0
        val discount = payload?.discount ?: 0.0
        val cashback = payload?.cashback ?: 0.0

        val htmlBuilder = StringBuilder()
        htmlBuilder.append("<html><body style=\"font-family: monospace; width: 100%; margin: 0; padding: 0;\">")

        htmlBuilder.append("<div style=\"text-align: center;\">")
        htmlBuilder.append("<h2 style=\"margin: 5px 0;\">${escapeHtml(brandName)}</h2>")
        if (!brandName.equals(receiptHeader, ignoreCase = true)) {
            htmlBuilder.append("<h3 style=\"margin: 5px 0;\">${escapeHtml(receiptHeader)}</h3>")
        }
        if (receiptSubheader.isNotBlank()) {
            htmlBuilder.append("<p style=\"margin: 5px 0;\">${escapeHtml(receiptSubheader)}</p>")
        }
        htmlBuilder.append("</div>")

        htmlBuilder.append("<hr style=\"border: none; border-top: 1px dashed #000; margin: 10px 0;\">")

        htmlBuilder.append("<p style=\"margin: 5px 0;\">Pedido: ${escapeHtml(shortCode)}</p>")
        // SENHA (pickup_code): destaque junto do "Pedido:" — o hex continua sendo a
        // referência de suporte/admin. Ausente → linha não sai (recibo atual intacto).
        val pickupCode = cleanNullableText(payload?.pickup_code, "")
        if (pickupCode.isNotBlank()) {
            htmlBuilder.append("<p style=\"margin: 5px 0; font-weight: bold; font-size: 1.4em;\">Senha: ${escapeHtml(pickupCode)}</p>")
        }
        htmlBuilder.append("<p style=\"margin: 5px 0;\">Data: ${escapeHtml(date)}</p>")
        if (locationName.isNotBlank()) {
            htmlBuilder.append("<p style=\"margin: 5px 0;\">Local: ${escapeHtml(locationName)}</p>")
        }
        if (consumerDoc.isNotBlank()) {
            htmlBuilder.append("<p style=\"margin: 5px 0;\">Consumidor: ${escapeHtml(consumerDoc)}</p>")
        }

        htmlBuilder.append("<hr style=\"border: none; border-top: 1px dashed #000; margin: 10px 0;\">")

        if (items.isEmpty()) {
            htmlBuilder.append("<p style=\"margin: 5px 0;\">Sem itens</p>")
        } else {
            items.forEach { item ->
                val itemName = PrinterUtils.truncate(item.name, 22)
                htmlBuilder.append("<div style=\"display: flex; justify-content: space-between; margin: 3px 0;\">")
                htmlBuilder.append("<span>${escapeHtml("${item.quantity}x $itemName")}</span>")
                htmlBuilder.append("<span>${escapeHtml(PrinterUtils.formatCurrency(item.subtotal))}</span>")
                htmlBuilder.append("</div>")
            }
        }

        htmlBuilder.append("<hr style=\"border: none; border-top: 1px dashed #000; margin: 10px 0;\">")

        if (discount > 0.0) {
            htmlBuilder.append("<div style=\"display: flex; justify-content: space-between; margin: 3px 0;\">")
            htmlBuilder.append("<span>DESCONTO</span>")
            htmlBuilder.append("<span>${escapeHtml(PrinterUtils.formatCurrency(discount))}</span>")
            htmlBuilder.append("</div>")
        }

        if (cashback > 0.0) {
            htmlBuilder.append("<div style=\"display: flex; justify-content: space-between; margin: 3px 0;\">")
            htmlBuilder.append("<span>CASHBACK</span>")
            htmlBuilder.append("<span>${escapeHtml(PrinterUtils.formatCurrency(cashback))}</span>")
            htmlBuilder.append("</div>")
        }

        htmlBuilder.append("<div style=\"display: flex; justify-content: space-between; font-weight: bold; font-size: 1.1em; margin-top: 8px;\">")
        htmlBuilder.append("<span>TOTAL</span>")
        htmlBuilder.append("<span>${escapeHtml(PrinterUtils.formatCurrency(total))}</span>")
        htmlBuilder.append("</div>")

        htmlBuilder.append("<br>")
        htmlBuilder.append("<div style=\"text-align: center;\">")
        htmlBuilder.append("<p style=\"margin: 5px 0;\">Pagamento aprovado</p>")
        htmlBuilder.append("<p style=\"margin: 5px 0; font-weight: bold;\">${escapeHtml(pickupMessage)}</p>")
        if (receiptFooter.isNotBlank()) {
            htmlBuilder.append("<p style=\"margin: 5px 0; font-style: italic;\">${escapeHtml(receiptFooter)}</p>")
        }
        htmlBuilder.append("</div>")

        htmlBuilder.append(folgaAntesDoCorteHtml)
        htmlBuilder.append("</body></html>")

        return htmlBuilder.toString()
    }

    /**
     * OS-401: o papel do check-in com o mapa do lugar (ver `MapaDoCheckin.kt`). Fora da
     * fila do servidor (check-in não é venda), mas com as regras de toda ficha: desenho
     * pronto ANTES de qualquer coisa ir para a impressora, impressora conferida antes,
     * a ficha inteira (desenho e corte) na fila de uma vez, e só conta como impressa
     * quando a impressora confirma. Rodar no `printExecutor` (uma ficha por vez).
     */
    fun imprimirMapaDoCheckin(
        mapa: MapaParaImprimir,
        /** Quando a tela pediu, em `SystemClock.elapsedRealtime()`: papel velho é descartado ([PrazoDoMapa]). */
        pedidoEmMs: Long,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        relogio: () -> Long = { SystemClock.elapsedRealtime() }
    ) {
        confirmacao.abrir()
        try {
            // Esperou demais (impressora sem papel, ficha que falhou na frente): a família
            // já foi. A fila da própria família não conta: ver PrazoDoMapa.
            PrazoDoMapa.conferir(pedidoEmMs, ultimoPapelSaiuEmMs, relogio(), "antes de começar")
            val printerInstance = printer
                ?: throw FalhaImpressao(MotivoFalhaImpressao.OUTRO, "Impressora nao inicializada")
            val inicio = System.currentTimeMillis()
            val desenho = try {
                DesenhistaDoMapa.desenhar(mapa)
            } catch (e: Exception) {
                throw FalhaImpressao(MotivoFalhaImpressao.OUTRO, "o desenho do mapa deu erro: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            }
            val utils = printerInstance.printerUtils
                ?: throw FalhaImpressao(MotivoFalhaImpressao.OUTRO, "EasyLayer sem PrinterUtils (mapa)")
            val paraAFila = try { utils.applyIntensityLevel(desenho, INTENSIDADE_DO_HTML) } catch (e: Exception) { null }
                ?: throw FalhaImpressao(MotivoFalhaImpressao.OUTRO, "a intensidade do desenho do mapa falhou")
            Log.d("PRINT_DEBUG", "Mapa do check-in desenhado em ${System.currentTimeMillis() - inicio} ms | ${desenho.width}x${desenho.height}")
            waitUntilPrinterReady(printerInstance, "antes_do_mapa")
            // A impressora pode ter levado até 12 s para ficar pronta (bobina trocada agora).
            PrazoDoMapa.conferir(pedidoEmMs, ultimoPapelSaiuEmMs, relogio(), "com a impressora pronta")
            enfileirarDesenho(printerInstance, paraAFila)
            printerInstance.cutPaper(CutType.PAPER_PARTIAL_CUT)
            confirmarFicha(printerInstance, "mapa do check-in")
            confirmacao.fechar()
            onSuccess()
        } catch (e: Exception) {
            confirmacao.fechar()
            Log.e("STTotem", "Falha ao imprimir o mapa do check-in", e)
            onError(if (e is FalhaImpressao) e.message ?: MotivoFalhaImpressao.OUTRO.marcar("mapa") else MotivoFalhaImpressao.OUTRO.marcar("Falha ao imprimir o mapa: ${e.message}"))
        }
    }

    /** OS-295: desenha o HTML (ver [DesenhoDaFicha]) e põe o desenho na fila. */
    private fun imprimirHtml(printerInstance: Printer, html: String, oQue: String): Int =
        enfileirarDesenho(printerInstance, desenhar(printerInstance, html, oQue))

    /**
     * Desenha o HTML e já o deixa PRONTO PARA A FILA (intensidade aplicada). Tudo o que
     * pode falhar fica aqui, antes de qualquer parte da ficha ir para a fila (OS-321,
     * revisão 2): no ingresso, cabeçalho e rodapé passam por aqui antes do primeiro
     * `printImage`, então uma falha não deixa cabeçalho e QR sem corte no papel.
     */
    private fun desenhar(printerInstance: Printer, html: String, oQue: String): Bitmap {
        val pronto = desenhoDaFicha.desenhar(html, oQue)
        val utils = printerInstance.printerUtils
            ?: throw FalhaImpressao(MotivoFalhaImpressao.OUTRO, "EasyLayer sem PrinterUtils ($oQue)")
        val paraAFila = try {
            utils.applyIntensityLevel(pronto.desenho, INTENSIDADE_DO_HTML)
        } catch (e: Exception) {
            null
        } ?: throw FalhaImpressao(MotivoFalhaImpressao.OUTRO, "a intensidade do desenho de $oQue falhou")
        Log.d(
            "PRINT_DEBUG",
            "Desenho de $oQue pronto em ${pronto.levouMs} ms | ${pronto.desenho.width}x${pronto.desenho.height}"
        )
        return paraAFila
    }

    /**
     * O mesmo desenho que o `printHtml` da EasyLayer faria, com a mesma ferramenta
     * dela (`Html2Bitmap` da Gertec) e os mesmos ajustes do `Html2BitmapTask`
     * (conferidos no bytecode da v2.1.7): 384 pontos, esperas de 10 ms, letra a
     * 150% e fundo branco. Muda o prazo, o nulo volta para quem chamou em vez de
     * derrubar o app, e o modo estrito fica DESLIGADO (OS-321, revisão 1): com ele
     * ligado, a página que dá sinal depois do prazo pode lançar erro no fio principal,
     * que é justamente a queda que esta ordem tira. Bloqueia até o desenho ficar pronto:
     * nunca chamar do fio principal (o [DesenhoDaFicha] confere).
     */
    private fun desenharComAGertec(html: String, prazoS: Long): Bitmap? =
        Html2Bitmap.Builder()
            .setContext(context.applicationContext)
            .setContent(WebViewContent.html(html))
            .setBitmapWidth(LARGURA_DO_PAPEL)
            .setMeasureDelay(10)
            .setScreenshotDelay(10)
            .setStrictMode(false)
            .setTimeout(prazoS)
            .setTextZoom(LETRA_DO_DESENHO)
            .setConfigurator(object : Html2BitmapConfigurator() {
                override fun configureWebView(webview: WebView) {
                    webview.setBackgroundColor(Color.WHITE)
                    webview.settings.textZoom = LETRA_DO_DESENHO
                }
            })
            .build()
            .bitmap

    /**
     * Põe na fila um desenho já pronto por [desenhar] (intensidade 8 aplicada), do jeito
     * que o `Printer.onHtml2BitmapCompleted` da EasyLayer punha (bytecode da v2.1.7):
     * `PrintConfig` com a largura do papel e o deslocamento padrão (que é o do
     * `printImage(PrintConfig, Bitmap)`). Só enfileira: nada aqui deve falhar no meio
     * de uma ficha. Devolve o número do pedido.
     */
    private fun enfileirarDesenho(printerInstance: Printer, desenhoPronto: Bitmap): Int {
        val config = PrintConfig().apply { width = LARGURA_DO_PAPEL }
        return printerInstance.printImage(config, desenhoPronto)
    }

    /**
     * Espera a ficha mandada até o corte sair inteira: a fila da EasyLayer vazia e
     * sem corte pendente ([FilaDaImpressora]). Erro da impressora ou fila parada
     * viram [FalhaImpressao]: o job vai para o servidor como `failed`, com o
     * motivo, e a tela mostra a falha. Nunca reimprime sozinho (pode já ter saído
     * papel). OS-161; OS-206 trocou o "número do corte" pela fila vazia.
     */
    private fun confirmarFicha(printerInstance: Printer, oQue: String) {
        val fila = FilaDaImpressora.ler(printerInstance)
        if (fila == null) {
            // SDK diferente do conferido: segue como antes da OS-161 (getStatus) em vez
            // de travar toda venda. Fica no log. Sem a fila para ler, dá ao corte o
            // tempo que as esperas antigas davam (OS-250 tirou as esperas do caminho normal).
            Log.e("PRINT_DEBUG", "Fila da EasyLayer ilegível: $oQue sem confirmação da impressora")
            Thread.sleep(1_500L)
            waitUntilPrinterReady(printerInstance, "apos_corte_sem_fila")
            return
        }
        when (val r = confirmacao.esperarAte(confirmacaoPrazoMs) { fila.terminou() }) {
            is ConfirmacaoImpressora.Resultado.Confirmado -> {
                ultimoPapelSaiuEmMs = SystemClock.elapsedRealtime()
                Log.d("PRINT_DEBUG", "Impressora terminou: $oQue (fila vazia, corte feito)")
            }
            is ConfirmacaoImpressora.Resultado.Falhou -> throw FalhaImpressao(
                motivoDoErroDaImpressora(r.causa),
                "a impressora avisou erro em $oQue: ${r.causa}"
            )
            is ConfirmacaoImpressora.Resultado.SemResposta -> throw FalhaImpressao(
                MotivoFalhaImpressao.SEM_CONFIRMACAO,
                "a impressora não terminou $oQue em ${r.prazoMs / 1000} s"
            )
        }
    }

    // A EasyLayer manda "Printer out of paper" quando reconhece a falta de papel;
    // o resto chega como "Erro durante a impressão: <código>" (o código 1 também é
    // falta de papel, OS-386: ver MotivoFalhaImpressao.daCausaDaImpressora).
    private fun motivoDoErroDaImpressora(causa: String): MotivoFalhaImpressao =
        MotivoFalhaImpressao.daCausaDaImpressora(causa)

    private fun waitUntilPrinterReady(
        printerInstance: Printer,
        stage: String
    ) {
        val startedAt = System.currentTimeMillis()

        while (true) {
            val status = printerInstance.getStatus()
            if (status == Status.OK) {
                Log.d("PRINT_DEBUG", "Impressora OK em '$stage'")
                return
            }

            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed >= readyPollTimeoutMs) {
                throw FalhaImpressao(
                    if (status == Status.OUT_OF_PAPER) MotivoFalhaImpressao.SEM_PAPEL
                    else MotivoFalhaImpressao.ERRO_DA_IMPRESSORA,
                    "Impressora nao voltou para OK em '$stage'. Status=$status"
                )
            }

            Log.d(
                "PRINT_DEBUG",
                "Aguardando impressora ficar OK em '$stage' | status=$status | elapsed=${elapsed}ms"
            )

            Thread.sleep(readyPollIntervalMs)
        }
    }

    private fun requirePrinterInitialized(onError: (String) -> Unit): Printer? {
        val printerInstance = printer
        if (printerInstance == null) {
            onError(MotivoFalhaImpressao.OUTRO.marcar("Impressora nao inicializada"))
            return null
        }
        return printerInstance
    }

    private fun normalizeNullable(value: String?): String? {
        val trimmed = value?.trim()
        return if (trimmed.isNullOrEmpty() || trimmed.equals("null", ignoreCase = true)) {
            null
        } else {
            trimmed
        }
    }

    private fun cleanNullableText(value: String?, fallback: String = ""): String {
        return PrinterUtils.sanitizeText(normalizeNullable(value) ?: fallback)
    }

    private fun escapeHtml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
    }

    private fun mapPrinterError(error: PrinterError): String {
        return when (error.code) {
            PrinterErrorCode.PRINTER_OUT_OF_PAPER.ordinal -> "Impressora sem papel"
            PrinterErrorCode.PRINTER_NOT_READY.ordinal -> "Impressora nao pronta"
            else -> "Erro na impressora"
        }
    }

    private companion object {
        // Valores do printHtml da EasyLayer v2.1.7 (Printer.MAX_PRINT_WIDTH,
        // Html2BitmapTask: setTextZoom(150), Printer.onHtml2BitmapCompleted:
        // applyIntensityLevel(bitmap, 8)). Trocou o .aar? Conferir de novo.
        const val LARGURA_DO_PAPEL = 384
        const val LETRA_DO_DESENHO = 150
        const val INTENSIDADE_DO_HTML = 8

        // OS-294: os mesmos números da ficha da maquininha (STSmartPOS,
        // PrinterManager: FICHA_LARGURA_UTIL, NOME_*, MARCA_*), em pontos do papel.
        const val FICHA_LARGURA_UTIL = 344f
        const val NOME_MAIOR = 40f
        const val NOME_MENOR_NUMA_LINHA = 32f
        const val NOME_MENOR = 22f
        const val MARCA_MAIOR = 24f
        const val MARCA_MENOR = 18f
    }
}
