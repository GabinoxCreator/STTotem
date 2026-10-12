package br.com.st.totem

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.shadows.ShadowSystemProperties

/**
 * OS-214: o "app_aberto" leva como a sessão anterior acabou. Os casos são os do domingo
 * 11/10 no Made: aparelho que acabou de ligar (energia ou alguém desligou) e app que
 * caiu com o aparelho ligado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SaidaAnteriorTest {

    private val app = RuntimeEnvironment.getApplication()

    private fun registrarSaida(motivo: Int, quandoMs: Long, descricao: String? = null) {
        val am = app.getSystemService(ActivityManager::class.java)
        val saida = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(app.packageName)
            .setReason(motivo)
            .setTimestamp(quandoMs)
            .setDescription(descricao)
            .setImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            .build()
        shadowOf(am).addApplicationExitInfo(saida)
    }

    // 11/10/2026 22:08:01 em Brasília = 12/10/2026 01:08:01 UTC
    private val domingo2208 = 1791767281000L

    @Test
    fun `aparelho recém-ligado e app que caiu ficam no detalhe, com hora e motivo legível`() {
        registrarSaida(ApplicationExitInfo.REASON_CRASH, domingo2208, "java.lang.IllegalStateException")

        val detalhe = SaidaAnterior.preencher(app, JSONObject().put("versao", "1.37.0"),
            ligadoHaMs = 95_000L, agoraMs = domingo2208 + 60_000L)

        assertEquals("a versão continua lá", "1.37.0", detalhe.getString("versao"))
        assertEquals(95L, detalhe.getLong("ligado_ha_s"))
        assertEquals("2026-10-12T01:09:01.000Z", detalhe.getString("relogio"))
        val saidas = detalhe.getJSONArray("saidas")
        assertEquals(1, saidas.length())
        val ultima = saidas.getJSONObject(0)
        assertEquals("app_quebrou", ultima.getString("motivo"))
        assertEquals(ApplicationExitInfo.REASON_CRASH, ultima.getInt("codigo"))
        assertEquals("2026-10-12T01:08:01.000Z", ultima.getString("quando"))
        assertEquals("java.lang.IllegalStateException", ultima.getString("descricao"))
    }

    @Test
    fun `no máximo 3 saídas, a mais nova primeiro`() {
        registrarSaida(ApplicationExitInfo.REASON_SIGNALED, domingo2208 - 3_600_000L)
        registrarSaida(ApplicationExitInfo.REASON_LOW_MEMORY, domingo2208 - 1_800_000L)
        registrarSaida(ApplicationExitInfo.REASON_ANR, domingo2208 - 600_000L)
        registrarSaida(ApplicationExitInfo.REASON_USER_REQUESTED, domingo2208)

        val saidas = SaidaAnterior.saidasRecentes(app)

        assertEquals(3, saidas.length())
        assertEquals("fechado_pelo_usuario", saidas.getJSONObject(0).getString("motivo"))
        assertEquals("app_travou", saidas.getJSONObject(1).getString("motivo"))
        assertEquals("pouca_memoria", saidas.getJSONObject(2).getString("motivo"))
    }

    @Test
    fun `sem registro de saída vira lista vazia, e descrição ausente vira nulo de verdade`() {
        assertEquals(0, SaidaAnterior.saidasRecentes(app).length())

        registrarSaida(ApplicationExitInfo.REASON_OTHER, domingo2208, descricao = null)
        val ultima = SaidaAnterior.saidasRecentes(app).getJSONObject(0)
        assertTrue("descrição nula sai como null no JSON", ultima.isNull("descricao"))
        assertFalse("nunca a palavra \"null\"", ultima.toString().contains("\"descricao\":\"null\""))
    }

    @Test
    fun `motivo da partida entra quando o sistema deixa ler, e só o que tem valor`() {
        ShadowSystemProperties.override("sys.boot.reason", "shutdown,userrequested")
        ShadowSystemProperties.override("ro.boot.bootreason", "")

        val boot = SaidaAnterior.motivoDoBoot()

        assertEquals("shutdown,userrequested", boot.getString("sys.boot.reason"))
        assertFalse("vazio fica de fora", boot.has("ro.boot.bootreason"))
    }

    @Test
    fun `todos os motivos do Android têm nome, e código novo não quebra`() {
        val esperados = mapOf(
            ApplicationExitInfo.REASON_UNKNOWN to "desconhecido",
            ApplicationExitInfo.REASON_EXIT_SELF to "app_saiu_sozinho",
            ApplicationExitInfo.REASON_SIGNALED to "morto_por_sinal",
            ApplicationExitInfo.REASON_LOW_MEMORY to "pouca_memoria",
            ApplicationExitInfo.REASON_CRASH to "app_quebrou",
            ApplicationExitInfo.REASON_CRASH_NATIVE to "app_quebrou_nativo",
            ApplicationExitInfo.REASON_ANR to "app_travou",
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "falha_ao_abrir",
            ApplicationExitInfo.REASON_PERMISSION_CHANGE to "permissao_mudou",
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "uso_excessivo",
            ApplicationExitInfo.REASON_USER_REQUESTED to "fechado_pelo_usuario",
            ApplicationExitInfo.REASON_USER_STOPPED to "parado_pelo_usuario",
            ApplicationExitInfo.REASON_DEPENDENCY_DIED to "dependencia_caiu",
            ApplicationExitInfo.REASON_OTHER to "outro",
            ApplicationExitInfo.REASON_FREEZER to "congelado",
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to "pacote_mudou",
            ApplicationExitInfo.REASON_PACKAGE_UPDATED to "app_atualizado",
        )
        for ((codigo, nome) in esperados) assertEquals(nome, SaidaAnterior.nomeDoMotivo(codigo))
        assertEquals("codigo_99", SaidaAnterior.nomeDoMotivo(99))
    }
}

/** Android 10 (antes do ApplicationExitInfo): a abertura não quebra e manda o que dá. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SaidaAnteriorAndroid10Test {

    @Test
    fun `sem ApplicationExitInfo a lista vem vazia e o resto continua`() {
        val app = RuntimeEnvironment.getApplication()
        val detalhe = SaidaAnterior.preencher(app, JSONObject().put("versao", "1.37.0"), ligadoHaMs = 42_000L)

        assertEquals("1.37.0", detalhe.getString("versao"))
        assertEquals(42L, detalhe.getLong("ligado_ha_s"))
        assertEquals(0, detalhe.getJSONArray("saidas").length())
    }
}
