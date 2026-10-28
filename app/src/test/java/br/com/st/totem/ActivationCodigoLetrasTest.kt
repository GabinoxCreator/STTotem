package br.com.st.totem

import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * OS-337: na tela "Entrar na conta", modo código com letras, depois de um código recusado
 * ("já foi usado") o botão ficava apagado mesmo digitando outro código.
 * A tela é montada de verdade (Robolectric), posta no modo CONTA (sem gravar credencial),
 * o código é recusado pelo mesmo método do app (`morto`) e o que se lê é o botão da tela.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActivationCodigoLetrasTest {

    private fun campoDe(a: Any, nome: String): java.lang.reflect.Field =
        a.javaClass.getDeclaredField(nome).also { it.isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun <T> campo(a: Any, nome: String): T = campoDe(a, nome).get(a) as T

    private fun chamar(a: Any, nome: String, vararg args: Any?): Any? {
        val m = a.javaClass.declaredMethods.first { it.name == nome && it.parameterTypes.size == args.size }
        m.isAccessible = true
        return m.invoke(a, *args)
    }

    private fun estado(a: Any) = campo<Any>(a, "estadoCodigo").toString()

    /** Tela "Entrar na conta" (modo CONTA, aparelho sem credencial gravada), como no totem sem código de aparelho. */
    private fun telaEntrarNaConta(): ActivationActivity {
        val tela = Robolectric.buildActivity(ActivationActivity::class.java).create().get()
        campoDe(tela, "semAparelho").set(tela, true)
        val f = campoDe(tela, "modo")
        f.set(tela, f.type.enumConstants!!.first { it.toString() == "CONTA" })
        chamar(tela, "aplicarModo")
        chamar(tela, "mostrarLetras", true)
        return tela
    }

    private fun botao(tela: Any) = campo<TextView>(tela, "botao")

    @Test
    fun codigoDeLetrasRecusadoVoltaAoNormalAoDigitarOutro() {
        val tela = telaEntrarNaConta()
        val letras = campo<EditText>(tela, "campoLetras")

        letras.setText("ABC123")
        assertEquals("Entrar na conta", botao(tela).text.toString())
        assertTrue("código completo acende o botão", botao(tela).isEnabled)

        // o servidor respondeu "já foi usado": o mesmo caminho do app
        chamar(tela, "morto", "Este código já foi usado", "Gere outro.", null)
        chamar(tela, "pintar")
        assertEquals("MORTO", estado(tela))
        assertFalse("recusado apaga o botão", botao(tela).isEnabled)

        letras.setText("XYZ789") // digita outro código
        assertEquals("NORMAL", estado(tela))
        assertEquals("Entrar na conta", botao(tela).text.toString())
        assertTrue("o código novo acende o botão", botao(tela).isEnabled)
    }

    @Test
    fun codigoIncompletoNaoAcendeOBotao() {
        val tela = telaEntrarNaConta()
        val letras = campo<EditText>(tela, "campoLetras")
        letras.setText("ABC123")
        chamar(tela, "morto", "Este código já foi usado", "Gere outro.", null)
        chamar(tela, "pintar")
        letras.setText("XYZ")
        assertEquals("NORMAL", estado(tela))
        assertFalse("5 ou menos caracteres não acende", botao(tela).isEnabled)
    }

    @Test
    fun mexerNoCodigoCancelaARetentativaComOCodigoAntigo() {
        val tela = telaEntrarNaConta()
        val letras = campo<EditText>(tela, "campoLetras")
        letras.setText("ABC123")
        chamar(tela, "agendarRetentativa", "ABC123", 5_000L)
        assertNotNull(campo<Any?>(tela, "retentativa"))
        letras.setText("XYZ789")
        assertNull("a retentativa do código antigo não pode disparar", campo<Any?>(tela, "retentativa"))
    }
}
