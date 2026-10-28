package br.com.st.totem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.TimeoutException

/**
 * OS-295: desenho que não fica pronto vira falha com motivo, nunca queda.
 * O desenhista falso faz o papel do `Html2Bitmap` da Gertec, que devolve nulo
 * quando o prazo passa (bytecode da EasyLayer v2.1.7).
 */
class DesenhoDaFichaTest {

    private fun falhaDe(bloco: () -> Unit): FalhaImpressao {
        try {
            bloco()
        } catch (e: FalhaImpressao) {
            return e
        }
        fail("esperava FalhaImpressao")
        throw IllegalStateException()
    }

    @Test
    fun `desenho pronto volta com o tempo que levou`() {
        var agora = 1_000L
        val d = DesenhoDaFicha<String>(
            desenhista = { html, _ -> agora += 700; "desenho de $html" },
            relogio = { agora }
        )
        val pronto = d.desenhar("<p>ficha</p>", "ficha")
        assertEquals("desenho de <p>ficha</p>", pronto.desenho)
        assertEquals(700L, pronto.levouMs)
    }

    @Test
    fun `o prazo pedido ao desenhista e o da constante, nao os 5 s da EasyLayer`() {
        var prazoPedido = -1L
        DesenhoDaFicha<String>(desenhista = { _, prazo -> prazoPedido = prazo; "ok" }).desenhar("x", "ficha")
        assertEquals(DesenhoDaFicha.PRAZO_S, prazoPedido)
        assertTrue(DesenhoDaFicha.PRAZO_S > 5)
    }

    @Test
    fun `desenho nulo vira falha com motivo outro e o nome da ficha`() {
        var agora = 0L
        val d = DesenhoDaFicha<String>(
            desenhista = { _, _ -> agora += 15_000; null },
            relogio = { agora }
        )
        val falha = falhaDe { d.desenhar("<p/>", "cabeçalho do ingresso 1/2") }
        assertEquals(MotivoFalhaImpressao.OUTRO, falha.motivo)
        val texto = falha.message!!
        assertTrue(texto, texto.startsWith("[outro] "))
        assertTrue(texto, "cabeçalho do ingresso 1/2" in texto)
        assertTrue(texto, "15 s" in texto)
        // O servidor e a tela leem o motivo de volta pelo código entre colchetes.
        assertEquals(MotivoFalhaImpressao.OUTRO, MotivoFalhaImpressao.de("Falha ao imprimir ingresso: $texto"))
    }

    @Test
    fun `prazo encurtado (bancada de depuracao) chega ao desenhista e ao texto da falha`() {
        var prazoPedido = -1L
        val d = DesenhoDaFicha<String>(
            desenhista = { _, prazo -> prazoPedido = prazo; null },
            prazoS = { 0L }
        )
        val falha = falhaDe { d.desenhar("<p/>", "ficha") }
        assertEquals(0L, prazoPedido)
        assertTrue(falha.message!!, "em 0 s" in falha.message!!)
        assertEquals(MotivoFalhaImpressao.OUTRO, falha.motivo)
    }

    @Test
    fun `erro do desenhista vira falha, nao escapa`() {
        val d = DesenhoDaFicha<String>(desenhista = { _, _ -> throw TimeoutException("demorou") })
        val falha = falhaDe { d.desenhar("<p/>", "resumo") }
        assertEquals(MotivoFalhaImpressao.OUTRO, falha.motivo)
        assertTrue(falha.message!!, "TimeoutException" in falha.message!!)
    }

    @Test
    fun `no fio principal recusa sem chamar o desenhista (travaria o app)`() {
        var chamou = false
        val d = DesenhoDaFicha<String>(
            desenhista = { _, _ -> chamou = true; "ok" },
            noFioPrincipal = { true }
        )
        val falha = falhaDe { d.desenhar("<p/>", "ficha") }
        assertEquals(MotivoFalhaImpressao.OUTRO, falha.motivo)
        assertEquals(false, chamou)
    }
}
