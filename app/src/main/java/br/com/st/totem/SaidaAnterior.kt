package br.com.st.totem

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * OS-214 (12/10/2026): ao abrir, o totem conta ao servidor como a sessão anterior acabou.
 *
 * Domingo 11/10 os 6 totens do Made apagaram entre 21h53 e 22h47 e o servidor só viu o
 * pulso parar: não dava para saber se faltou energia, se alguém desligou ou se o app caiu.
 * O Android guarda há quanto tempo o aparelho está ligado e, do 11 em diante, como o
 * processo do app terminou (ApplicationExitInfo). O log "app_aberto" (totem_logs) passa a
 * levar isso no `detail`:
 *  - `ligado_ha_s`: segundos desde que o aparelho ligou. Poucos minutos = o aparelho acabou
 *    de ligar, então a sessão anterior acabou com o APARELHO desligando (energia, botão ou
 *    religada), não só o app;
 *  - `saidas`: os últimos fins do processo do app, o mais novo primeiro, com motivo e hora
 *    (`quando`, relógio do aparelho). Se o mais novo for bem anterior ao último pulso da
 *    sessão anterior, o fim nem chegou a ser registrado: o aparelho perdeu energia de repente;
 *  - `boot`: o que o sistema diz da última partida, quando o Android deixa o app ler;
 *  - `relogio`: a hora do aparelho agora, para comparar `quando` com a hora do servidor.
 * Nada aqui pode travar ou derrubar a abertura: tudo é lido fora da thread principal
 * (MainActivity) e cada parte que falhar fica de fora.
 */
object SaidaAnterior {

    private const val MAX_SAIDAS = 3

    /** Acrescenta o que se sabe da sessão anterior ao [detalhe] do "app_aberto". Nunca lança. */
    fun preencher(
        context: Context,
        detalhe: JSONObject,
        ligadoHaMs: Long = SystemClock.elapsedRealtime(),
        agoraMs: Long = System.currentTimeMillis()
    ): JSONObject {
        try { detalhe.put("ligado_ha_s", ligadoHaMs / 1000) } catch (_: Throwable) {}
        try { detalhe.put("relogio", isoUtc(agoraMs)) } catch (_: Throwable) {}
        try { detalhe.put("saidas", saidasRecentes(context)) } catch (_: Throwable) {}
        try {
            val boot = motivoDoBoot()
            if (boot.length() > 0) detalhe.put("boot", boot)
        } catch (_: Throwable) {}
        return detalhe
    }

    /** Os últimos fins do processo deste app (Android 11+), o mais novo primeiro. */
    fun saidasRecentes(context: Context, max: Int = MAX_SAIDAS): JSONArray =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) saidasDoSistema(context, max) else JSONArray()

    @RequiresApi(Build.VERSION_CODES.R)
    private fun saidasDoSistema(context: Context, max: Int): JSONArray {
        val lista = JSONArray()
        val am = context.getSystemService(ActivityManager::class.java) ?: return lista
        for (saida in am.getHistoricalProcessExitReasons(context.packageName, 0, max).take(max)) {
            lista.put(
                JSONObject()
                    .put("motivo", nomeDoMotivo(saida.reason))
                    .put("codigo", saida.reason)
                    .put("quando", isoUtc(saida.timestamp))
                    .put("descricao", saida.description?.takeIf { it.isNotBlank() }?.take(200) ?: JSONObject.NULL)
                    .put("importancia", saida.importance)
                    .put("status", saida.status)
            )
        }
        return lista
    }

    /** Nome legível do `ApplicationExitInfo.REASON_*` (valores conferidos no android.jar 35). */
    fun nomeDoMotivo(codigo: Int): String = when (codigo) {
        0 -> "desconhecido"          // REASON_UNKNOWN
        1 -> "app_saiu_sozinho"      // REASON_EXIT_SELF
        2 -> "morto_por_sinal"       // REASON_SIGNALED
        3 -> "pouca_memoria"         // REASON_LOW_MEMORY
        4 -> "app_quebrou"           // REASON_CRASH
        5 -> "app_quebrou_nativo"    // REASON_CRASH_NATIVE
        6 -> "app_travou"            // REASON_ANR
        7 -> "falha_ao_abrir"        // REASON_INITIALIZATION_FAILURE
        8 -> "permissao_mudou"       // REASON_PERMISSION_CHANGE
        9 -> "uso_excessivo"         // REASON_EXCESSIVE_RESOURCE_USAGE
        10 -> "fechado_pelo_usuario" // REASON_USER_REQUESTED
        11 -> "parado_pelo_usuario"  // REASON_USER_STOPPED
        12 -> "dependencia_caiu"     // REASON_DEPENDENCY_DIED
        13 -> "outro"                // REASON_OTHER
        14 -> "congelado"            // REASON_FREEZER
        15 -> "pacote_mudou"         // REASON_PACKAGE_STATE_CHANGE
        16 -> "app_atualizado"       // REASON_PACKAGE_UPDATED
        else -> "codigo_$codigo"
    }

    /**
     * Motivo da última partida do aparelho ("reboot", "shutdown,userrequested", "cold"...),
     * só o que o Android deixar ler. Propriedade bloqueada ou vazia fica de fora.
     */
    fun motivoDoBoot(): JSONObject {
        val boot = JSONObject()
        for (chave in listOf("sys.boot.reason", "persist.sys.boot.reason", "ro.boot.bootreason", "persist.sys.boot.reason.history")) {
            val valor = lerPropriedade(chave)?.trim()
            if (!valor.isNullOrEmpty()) boot.put(chave, valor.take(400))
        }
        return boot
    }

    // Leitura por reflexão: SystemProperties não é API pública. Bloqueada (Android novo ou
    // SELinux) = nulo, e a parte "boot" só fica de fora do log.
    @SuppressLint("PrivateApi")
    private fun lerPropriedade(chave: String): String? = try {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, chave) as? String
    } catch (_: Throwable) {
        null
    }

    private fun isoUtc(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))
}
