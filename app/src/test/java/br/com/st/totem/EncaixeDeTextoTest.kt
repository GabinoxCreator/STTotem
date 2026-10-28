package br.com.st.totem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OS-199 (POS), trazido para o totem na OS-294: o nome do produto nunca é cortado. Régua falsa: cada letra mede
 * metade do tamanho da fonte (perto do negrito de verdade).
 */
class EncaixeDeTextoTest {

    private val regua: (String, Float) -> Float = { t, tamanho -> t.length * tamanho * 0.5f }

    private fun nome(texto: String) =
        EncaixeDeTexto.encaixar(texto, 344f, 40f, 32f, 22f, 2, regua)

    @Test
    fun `nome curto fica numa linha na letra maior`() {
        val r = nome("Água")
        assertEquals(listOf("Água"), r.linhas)
        assertEquals(40f, r.tamanho)
    }

    @Test
    fun `nome comprido quebra por palavra em duas linhas sem perder nada`() {
        val r = nome("Stella Pure Gold Long Neck")
        assertEquals(2, r.linhas.size)
        assertEquals("Stella Pure Gold Long Neck", r.linhas.joinToString(" "))
        r.linhas.forEach { assertTrue(regua(it, r.tamanho) <= 344f) }
    }

    @Test
    fun `a quebra em duas linhas sai equilibrada`() {
        val r = nome("Stella Pure Gold Long Neck")
        assertEquals(listOf("Stella Pure", "Gold Long Neck"), r.linhas)
    }

    @Test
    fun `nome medio prefere uma linha um pouco menor a duas linhas`() {
        val r = nome("Heineken Long Neck") // 18 letras: 360 em 40, 342 em 38
        assertEquals(listOf("Heineken Long Neck"), r.linhas)
        assertEquals(38f, r.tamanho)
    }

    @Test
    fun `nome enorme diminui a letra e nunca corta`() {
        val texto = "Combo Promocional Cerveja Artesanal IPA Duplo Lupulo 600ml"
        val r = nome(texto)
        assertEquals(texto, r.linhas.joinToString(" "))
        r.linhas.forEach { assertTrue(regua(it, r.tamanho) <= 344f) }
    }

    @Test
    fun `palavra que sozinha nao cabe e partida por letra sem sumir nada`() {
        val texto = "Refrigeranteeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        val r = nome(texto)
        assertEquals(texto, r.linhas.joinToString(""))
        r.linhas.forEach { assertTrue(regua(it, r.tamanho) <= 344f) }
    }

    @Test
    fun `espacos sobrando nao viram linha vazia`() {
        val r = nome("  Coca   Cola  ")
        assertEquals(listOf("Coca Cola"), r.linhas)
    }
}
