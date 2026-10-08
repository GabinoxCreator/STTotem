package br.com.st.totem

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OS-206: a ficha só termina com a fila da EasyLayer vazia e sem corte pendente.
 * O falso imita os dois campos do `Printer` v2.1.7 (conferidos no bytecode):
 * `printRequests` (do objeto) e `cutIsOn` (estático).
 */
class FilaDaImpressoraTest {

    @Suppress("unused")
    class PrinterFalso {
        private val printRequests = LinkedHashMap<Int, Any>()
        fun enfileirar(n: Int) { printRequests[n] = Any() }
        fun tirar(n: Int) { printRequests.remove(n) }
        companion object {
            @JvmStatic private var cutIsOn = false
            fun corte(pendente: Boolean) { cutIsOn = pendente }
        }
    }

    class SemOsCampos

    @Test
    fun `ficha na fila nao terminou`() {
        val p = PrinterFalso()
        PrinterFalso.corte(false)
        p.enfileirar(1); p.enfileirar(2)
        val fila = FilaDaImpressora.ler(p)!!
        assertFalse(fila.terminou())
    }

    @Test
    fun `fila vazia com corte pendente nao terminou`() {
        // Corte mandado enquanto a impressão anterior roda: a EasyLayer corta no fim dela.
        val p = PrinterFalso()
        PrinterFalso.corte(true)
        val fila = FilaDaImpressora.ler(p)!!
        assertFalse(fila.terminou())
        PrinterFalso.corte(false)
        assertTrue(fila.terminou())
    }

    @Test
    fun `fila vazia e corte feito terminou`() {
        val p = PrinterFalso()
        PrinterFalso.corte(false)
        p.enfileirar(5)
        val fila = FilaDaImpressora.ler(p)!!
        assertFalse(fila.terminou())
        p.tirar(5)
        assertTrue(fila.terminou())
    }

    @Test
    fun `o Printer da EasyLayer em app libs tem os dois campos`() {
        // Trocou o .aar? Este teste quebra antes de o totem ir para a rua.
        val c = br.com.gertec.easylayer.printer.Printer::class.java
        val pedidos = c.getDeclaredField("printRequests")
        assertTrue(Map::class.java.isAssignableFrom(pedidos.type))
        assertFalse(java.lang.reflect.Modifier.isStatic(pedidos.modifiers))
        val corte = c.getDeclaredField("cutIsOn")
        assertTrue(corte.type == java.lang.Boolean.TYPE)
        assertTrue(java.lang.reflect.Modifier.isStatic(corte.modifiers))
    }

    @Test
    fun `sdk sem os campos devolve nulo em vez de quebrar`() {
        assertNull(FilaDaImpressora.ler(SemOsCampos()))
        assertNotNull(FilaDaImpressora.ler(PrinterFalso()))
    }
}
