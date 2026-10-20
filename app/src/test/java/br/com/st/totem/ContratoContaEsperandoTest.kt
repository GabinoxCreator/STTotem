package br.com.st.totem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Contrato das portas da OS-278 (19/10/2026, "pôr o totem numa conta à distância"),
 * escrito a partir do totem-web `supabase/functions/`:
 *  • `device-pending-account`: "tenho conta esperando?" (a tela "Entrar na conta"
 *    pergunta a cada 10 s, com x-device-key);
 *  • `totem-heartbeat` com `revoked:true` (só com x-device-key válida).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContratoContaEsperandoTest {

    // device-pending-account/index.ts: reserva encontrada
    private val esperando = """
        {
          "success": true,
          "pending": true,
          "activation_code": "12345678",
          "company_name": "Festpag Digital",
          "slot_name": "TOTEM APRESENTAÇÃO",
          "expires_at": "2026-10-20T20:00:00.000Z"
        }
    """.trimIndent()

    @Test
    fun `conta esperando e lida`() {
        val c = lerContaEsperando(esperando)!!
        assertEquals("12345678", c.codigo)
        assertEquals("Festpag Digital", c.nomeDaConta)
        assertEquals("TOTEM APRESENTAÇÃO", c.vaga)
    }

    @Test
    fun `toda chave da conta esperando tem decisao`() {
        val j = ContratoKit.json(esperando)
        ContratoKit.inventario("conta esperando", j, "",
            lidas = setOf("success", "pending", "activation_code", "company_name", "slot_name"),
            ignoradas = setOf("expires_at"))
        ContratoKit.leDeVerdade("conta esperando", j, listOf("pending", "activation_code", "company_name", "slot_name")) { lerContaEsperando(it.toString()) }
        ContratoKit.obrigatorios("conta esperando", j, listOf("activation_code")) { lerContaEsperando(it.toString()) }
        ContratoKit.nulosNaoViramTexto("conta esperando", j, listOf("company_name", "slot_name")) { lerContaEsperando(it.toString()) }
    }

    @Test
    fun `nada esperando e nulo, nao erro`() {
        // device-pending-account/index.ts: sem reserva
        assertNull(lerContaEsperando("""{"success":true,"pending":false}"""))
    }

    @Test
    fun `codigo fora do formato falha alto`() {
        val j = ContratoKit.json(esperando)
        for (ruim in listOf("ABC123", "1234567", "123456789", "null", "1234 5678")) {
            j.put("activation_code", ruim)
            try {
                lerContaEsperando(j.toString())
                fail("código '$ruim' passou")
            } catch (_: RespostaInvalida) {
            }
        }
    }

    @Test
    fun `servidor recusando vira erro com a mensagem dele`() {
        try {
            lerContaEsperando("""{"success":false,"stage":"auth","code":"auth_invalid","error":"Aparelho não reconhecido."}""")
            fail("recusa passou")
        } catch (e: RespostaInvalida) {
            assertEquals("Aparelho não reconhecido.", e.message)
        }
    }

    // totem-heartbeat/index.ts (OS-278): `revoked` só com x-device-key válida
    @Test
    fun `sinal de vida diz revogado com todas as letras`() {
        val naVaga = """{"ok":true,"totem_id":"11111111-1111-4111-8111-111111111111","revoked":true,"reason":"revoked","company_name":"Quintal Carioca"}"""
        assertEquals("Quintal Carioca", lerSinalDeVida(naVaga)?.nomeDaConta)
        val semVaga = """{"error":"Totem not found","revoked":true,"reason":"revoked","company_name":null}"""
        val s = lerSinalDeVida(semVaga)
        assertEquals(true, s != null)
        assertNull(s!!.nomeDaConta)
    }

    @Test
    fun `sinal de vida comum NUNCA tira da conta`() {
        assertNull(lerSinalDeVida("""{"ok":true,"totem_id":"11111111-1111-4111-8111-111111111111"}"""))
        assertNull(lerSinalDeVida("""{"error":"Totem not found"}"""))
        assertNull(lerSinalDeVida("""{"revoked":"null"}"""))
        assertNull(lerSinalDeVida("<html>gateway</html>"))
        assertNull(lerSinalDeVida(""))
        assertNull(lerSinalDeVida(null))
    }
}
