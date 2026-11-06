package br.com.st.totem

/**
 * Quantos papéis um trabalho da fila põe para fora, e o aviso de cada um que sai.
 *
 * ## Por que existe (OS-386, 06/11/2026)
 * A tela de "pedido pago" (`TotemSuccess.tsx`, totem-web) passou a mostrar
 * "Imprimindo N de M" e só libera o "Pronto! Retire as suas fichas." quando a
 * última ficha saiu. Até o app 1.42 ela só sabia do trabalho inteiro ("começou"
 * e "terminou"): no lote de 3 fichas a contagem pulava de 3 em 3. Desde o 1.43 o
 * app avisa CADA papel que a impressora confirmou (evento `totem-print-status`
 * com status "ficha", `fichaNumero` e `fichas`) e diz no "started" quantos papéis
 * o trabalho tem.
 *
 * [de] espelha o roteamento de `PrinterManager.printReceiptJob`: mudou lá, muda
 * aqui (e o `PapeisDoTrabalhoTest`).
 */
object PapeisDoTrabalho {

    fun de(job: PrintJob): Int {
        val payload = job.payload
        val tipo = job.type?.trim()?.lowercase()
        val fichas = payload?.unit_tickets.orEmpty().size
        val comComprovante = payload?.print_customer_receipt ?: true
        return when {
            tipo == "receipt" || tipo == "ticket" || tipo == "bingo_card" -> 1
            tipo == "ingresso" -> {
                // Ingresso sem qr_payload não sai (printIngresso descarta).
                val lista = payload?.ingressos.orEmpty()
                if (lista.isEmpty()) 1 else lista.count { !it.qr_payload.isNullOrBlank() }.coerceAtLeast(1)
            }
            fichas > 0 && comComprovante -> fichas + 1 // printSummaryPlusTickets: as fichas e o resumo
            fichas > 0 -> fichas // printVoucherTickets (o lote da edge)
            else -> 1 // resumo
        }
    }
}

/**
 * Conta os papéis de UM trabalho e avisa quem chamou a cada um que a impressora
 * confirmou (fila vazia e corte feito). O aviso nunca derruba a impressão: erro
 * nele fica só no log.
 */
class AvisoDePapel(
    private val total: Int,
    private val aoSair: (numero: Int, total: Int) -> Unit
) {
    private var saiu = 0

    /** A impressora confirmou mais um papel deste trabalho. */
    fun saiuUm() {
        saiu += 1
        try {
            aoSair(saiu, maxOf(total, saiu))
        } catch (_: Exception) {
            // o aviso para a tela é de cortesia: a ficha já saiu
        }
    }

    /** Quantos já saíram (para o teste e o log). */
    fun quantosSairam(): Int = saiu
}
