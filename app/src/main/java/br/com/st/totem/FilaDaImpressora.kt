package br.com.st.totem

/**
 * Lê a fila INTERNA da EasyLayer para saber quando a ficha terminou de verdade.
 *
 * ## Por que existe (OS-206, 08/10/2026)
 * O `Printer` da EasyLayer (v2.1.7, `app/libs`) guarda os pedidos ainda não
 * mandados à impressora no mapa `printRequests` e marca em `cutIsOn` (estático)
 * o corte que ficou para o fim da impressão em andamento. Conferido no bytecode:
 * - `PrintWorker$1.handleMessage` só tira o pedido do mapa depois de entregá-lo
 *   ao serviço da impressora;
 * - `processRequest` do CORTE ou corta na hora (`cuttingPaper`, que só volta
 *   depois do corte feito) ou liga `cutIsOn`;
 * - `Printer$1.onPrintFinish` (fim da impressão) faz o corte pendente, desliga
 *   `cutIsOn` e só então avisa o app;
 * - erro avisa o app ANTES de desligar `cutIsOn` (`handlerException`).
 * Então "mapa vazio e sem corte pendente", olhado DEPOIS de mandar o corte, quer
 * dizer: a ficha foi toda para a impressora e o corte já foi feito.
 *
 * O número do pedido não serve para isso: o serviço da impressora recusa pedido
 * novo enquanto imprime e o aviso sai com o número de outro (ver
 * [ConfirmacaoImpressora]).
 *
 * Leitura por reflexão porque o SDK não expõe nada disso. O APK não embaralha
 * nomes (`isMinifyEnabled = false`). Trocou o .aar da EasyLayer? Conferir os dois
 * campos no bytecode novo (`javap -p -c`) antes de subir.
 */
class FilaDaImpressora private constructor(
    private val pedidosNaFila: () -> Int,
    private val cortePendente: () -> Boolean
) {

    /** A ficha mandada até o corte já saiu inteira e foi cortada. */
    fun terminou(): Boolean = pedidosNaFila() == 0 && !cortePendente()

    companion object {
        /** `null` se o SDK mudou e os campos sumiram (o chamador decide o que fazer). */
        fun ler(printer: Any): FilaDaImpressora? = try {
            val classe = printer.javaClass
            val pedidos = classe.getDeclaredField("printRequests").apply { isAccessible = true }
            val corte = classe.getDeclaredField("cutIsOn").apply { isAccessible = true }
            // Confere já na leitura: tipo errado aqui é SDK diferente do conferido.
            (pedidos.get(printer) as Map<*, *>).size
            corte.getBoolean(null)
            FilaDaImpressora(
                pedidosNaFila = { (pedidos.get(printer) as Map<*, *>).size },
                cortePendente = { corte.getBoolean(null) }
            )
        } catch (e: Exception) {
            null
        }
    }
}
