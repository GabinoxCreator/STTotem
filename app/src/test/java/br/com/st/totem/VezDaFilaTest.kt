package br.com.st.totem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** OS-252: a ficha que saiu não vira falha por cronômetro de outro trabalho. */
class VezDaFilaTest {

    private var agora = 1_000L
    private fun vez() = VezDaFila(relogio = { agora }, buscaPerdidaMs = 30_000L)

    @Test
    fun `segunda busca nao sai enquanto a primeira nao voltou`() {
        val v = vez()
        val b = v.comecarBusca()
        assertNotEquals(0, b)
        assertEquals(0, v.comecarBusca())
        v.buscaSemTrabalho(b)
        assertNotEquals(0, v.comecarBusca())
    }

    @Test
    fun `nao busca com trabalho em mao`() {
        val v = vez()
        val b = v.comecarBusca(); v.assumir(b, "A")
        assertEquals(0, v.comecarBusca())
        assertTrue(v.darDesfecho("A"))
        assertEquals(0, v.comecarBusca()) // servidor ainda não recebeu
        v.liberar("A")
        assertNotEquals(0, v.comecarBusca())
    }

    @Test
    fun `caso do Made - cronometro velho de A nao marca falha em A nem em B`() {
        val v = vez()
        v.assumir(v.comecarBusca(), "A")
        assertTrue(v.darDesfecho("A"))      // impressora: saiu
        v.liberar("A")                      // servidor recebeu "printed"
        v.assumir(v.comecarBusca(), "B")
        assertFalse(v.darDesfecho("A"))     // cronômetro de A, 57 s depois: ignorado
        assertEquals("B", v.trabalhoEmMao())
        v.liberar("A")                      // resposta atrasada de A não solta B
        assertEquals("B", v.trabalhoEmMao())
        assertTrue(v.darDesfecho("B"))
    }

    @Test
    fun `primeiro desfecho vale - impressora depois do cronometro nao ganha a vez`() {
        val v = vez()
        v.assumir(v.comecarBusca(), "A")
        assertTrue(v.darDesfecho("A"))      // cronômetro
        assertFalse(v.darDesfecho("A"))     // impressora chegando depois
    }

    @Test
    fun `assumir so vale para a busca em andamento`() {
        val v = vez()
        assertFalse(v.assumir(7, "A"))      // resposta sem busca (cruzada)
        val b = v.comecarBusca(); assertTrue(v.assumir(b, "A"))
        assertFalse(v.assumir(b, "B"))
        assertEquals("A", v.trabalhoEmMao())
    }

    @Test
    fun `ficha impressa sem registro ocupa a fila sem novo desfecho`() {
        val v = vez()
        assertTrue(v.assumirSemBusca("A"))
        assertFalse(v.darDesfecho("A"))
        assertEquals(0, v.comecarBusca())
        v.liberar("A")
        assertNull(v.trabalhoEmMao())
        assertNotEquals(0, v.comecarBusca())
    }

    @Test
    fun `busca que nunca respondeu nao prende a fila`() {
        val v = vez()
        val perdida = v.comecarBusca()     // resposta caiu no meio, nenhum retorno
        agora += 29_000
        assertEquals(0, v.comecarBusca())   // ainda dentro do prazo
        agora += 2_000
        val nova = v.comecarBusca()
        assertNotEquals(0, nova)            // passou dos 30 s: busca nova sai
        assertFalse(v.assumir(perdida, "X")) // a perdida voltando tarde é ignorada
        v.buscaSemTrabalho(perdida)         // e não solta a busca nova
        assertEquals(0, v.comecarBusca())
        assertTrue(v.assumir(nova, "A"))
    }
}
