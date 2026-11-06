package br.com.st.totem

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * OS-386: quantos papéis cada trabalho da fila põe para fora. Espelha o
 * roteamento do PrinterManager.printReceiptJob; a tela conta "Imprimindo N de M"
 * com isso e com o aviso de cada papel.
 */
class PapeisDoTrabalhoTest {

    private fun ficha(n: Int) = UnitTicket(item_name = "Chopp", unit_number = n, total_units = 5)

    @Test
    fun `comprovante, ficha e cartela saem num papel`() {
        assertEquals(1, PapeisDoTrabalho.de(PrintJob(id = "R", type = "receipt", payload = PrintPayload(items = listOf(PrintItem("Chopp", 2))))))
        assertEquals(1, PapeisDoTrabalho.de(PrintJob(id = "F", type = "ticket", payload = PrintPayload(item_name = "Chopp", unit_number = 1))))
        assertEquals(1, PapeisDoTrabalho.de(PrintJob(id = "B", type = "bingo_card", payload = PrintPayload(numbers = listOf(1, 2, 3, 4, 5)))))
    }

    @Test
    fun `comprovante com fichas dentro (modo antigo) sai so o resumo, como o roteamento`() {
        val job = PrintJob(id = "R", type = "receipt", payload = PrintPayload(unit_tickets = listOf(ficha(1), ficha(2))))
        assertEquals(1, PapeisDoTrabalho.de(job))
    }

    @Test
    fun `o lote da edge (order_summary sem comprovante) conta uma por ficha`() {
        val lote = PrintJob(
            id = "L", type = "order_summary", print_mode = "summary_plus_unit_tickets",
            payload = PrintPayload(print_customer_receipt = false, unit_tickets = listOf(ficha(1), ficha(2), ficha(3)))
        )
        assertEquals(3, PapeisDoTrabalho.de(lote))
    }

    @Test
    fun `fichas com comprovante no mesmo trabalho contam o resumo tambem`() {
        val job = PrintJob(id = "S", type = "order_summary", payload = PrintPayload(print_customer_receipt = true, unit_tickets = listOf(ficha(1), ficha(2))))
        assertEquals(3, PapeisDoTrabalho.de(job))
    }

    @Test
    fun `ingresso conta os ingressos com QR, e o unico conta um`() {
        val dois = PrintJob(id = "I", type = "ingresso", payload = PrintPayload(ingressos = listOf(IngressoTicket(qr_payload = "a"), IngressoTicket(qr_payload = "b"), IngressoTicket(qr_payload = " "))))
        assertEquals(2, PapeisDoTrabalho.de(dois))
        assertEquals(1, PapeisDoTrabalho.de(PrintJob(id = "I1", type = "ingresso", payload = PrintPayload(qr_payload = "x"))))
    }

    @Test
    fun `sem nada no payload, um papel (o resumo de sempre)`() {
        assertEquals(1, PapeisDoTrabalho.de(PrintJob(id = "X")))
    }

    @Test
    fun `o aviso conta um a um e nunca derruba a impressao`() {
        val vistos = mutableListOf<Pair<Int, Int>>()
        val aviso = AvisoDePapel(3) { n, t -> vistos.add(n to t) }
        aviso.saiuUm(); aviso.saiuUm(); aviso.saiuUm()
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), vistos)

        val quebrado = AvisoDePapel(2) { _, _ -> throw IllegalStateException("tela fora") }
        quebrado.saiuUm()
        quebrado.saiuUm()
        assertEquals(2, quebrado.quantosSairam())
    }

    @Test
    fun `papel a mais do que o previsto nao mostra numero maior que o total`() {
        val vistos = mutableListOf<Pair<Int, Int>>()
        val aviso = AvisoDePapel(1) { n, t -> vistos.add(n to t) }
        aviso.saiuUm(); aviso.saiuUm()
        assertEquals(listOf(1 to 1, 2 to 2), vistos)
    }
}
