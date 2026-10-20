package br.com.st.totem

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

/**
 * OS-289 (20/10/2026): o totem volta sozinho para o app, preso no quiosque da Gertec.
 *
 * O quiosque da Gertec (Configurações › Quiosque, decisão do Gabriel de 20/10) grava o
 * nosso pacote em `Settings.System KIOSK_APP_PACKAGE_NAME` e o sistema prende a tela
 * (`LOCK_TASK_MODE_LOCKED`) toda vez que a tela do app volta para a frente. Quem ABRE o
 * app é o Launcher da Gertec, e só uma vez por boot. Então tudo que tira a tarefa do app
 * da tela solta a trava e deixa o totem na tela inicial do Android, solto, até alguém
 * tocar no ícone ou reiniciar (provado no TT-0037 na OS-288, Doca 283):
 *  - a atualização por cima (é assim que o MDM entrega versão nova): o Android mata o
 *    processo e ninguém reabre. A loja e o agente do MDM da Gertec não reabrem nosso app
 *    (só o "Abrir" na tela da loja; o serviço da Gertec só reabre pacote com
 *    "gertec.autostart" no nome);
 *  - o app pedindo `stopLockTask`: o firmware remove a tarefa de quem estiver preso
 *    (o "Sair do quiosque" do botão de ligar faz o mesmo: o app fecha);
 *  - o processo morrendo com o app na frente ("app died, no saved state"): queda do app,
 *    queda nativa, o Android matando, e os reinícios de propósito (SiTef travado, WebView
 *    caído).
 *
 * Aqui mora o "volta": o receptor de [Intent.ACTION_MY_PACKAGE_REPLACED] reabre a tela
 * principal, [reiniciarProcesso] agenda a reabertura antes de matar o processo,
 * [instalarGuardaDeQueda] agenda quando o app cai e [vigiar] cobre o resto. "Forçar
 * parada" não tem volta (o Android apaga os alarmes do app): só reiniciando. O Android
 * 10+ só deixa abrir tela a partir de segundo plano com uma das exceções dele; no SK-210 a
 * que serve é "Sobrepor a outros apps" (SYSTEM_ALERT_WINDOW) ligada para o ST Totem.
 * Sem ela, o pedido é recusado calado: por isso cada tentativa fica anotada e vai junto
 * no próximo "app_aberto" ([ultimaVolta]).
 */
object VoltaAoApp {

    private const val TAG = "QUIOSQUE"
    private const val PREFS = "sttotem_quiosque"
    const val EXTRA_MOTIVO = "volta_motivo"

    /** O pacote que o quiosque da Gertec prende, ou null se a chave não existe ou não pôde ser lida. */
    fun pacoteDoQuiosque(context: Context): String? = try {
        Settings.System.getString(context.contentResolver, "KIOSK_APP_PACKAGE_NAME")?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    /**
     * Como está o quiosque agora, para o "app_aberto" e para o maestro conferir antes de
     * mandar versão ao MDM: a chave aponta para nós, a trava, e se a volta tem permissão.
     */
    fun estado(context: Context): JSONObject {
        val obj = JSONObject()
        try {
            val pacote = pacoteDoQuiosque(context)
            obj.put("chave", when {
                pacote == null -> "desligada"
                pacote == context.packageName -> "ligada"
                else -> "outro_app"
            })
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            obj.put("trava", when (am.lockTaskModeState) {
                ActivityManager.LOCK_TASK_MODE_LOCKED -> "LOCKED"
                ActivityManager.LOCK_TASK_MODE_PINNED -> "PINNED"
                else -> "NONE"
            })
            obj.put("sobrepor", Settings.canDrawOverlays(context))
        } catch (_: Exception) {}
        return obj
    }

    /** A última tentativa de voltar (motivo, quando e se tinha a permissão). Lida e apagada pelo "app_aberto". */
    fun ultimaVolta(context: Context): JSONObject? = try {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val texto = prefs.getString("ultima_volta", null)
        prefs.edit().remove("ultima_volta").apply()
        texto?.let { JSONObject(it) }
    } catch (_: Exception) { null }

    private fun anotar(context: Context, motivo: String, erro: String? = null, desistiu: Boolean = false) {
        try {
            val volta = JSONObject()
                .put("motivo", motivo)
                .put("quando_ms", System.currentTimeMillis())
                .put("sobrepor", Settings.canDrawOverlays(context))
            if (erro != null) volta.put("erro", erro.take(200))
            if (desistiu) volta.put("desistiu", true)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("ultima_volta", volta.toString()).commit()
        } catch (_: Exception) {}
    }

    // Contra o laço de abre-e-cai preso no quiosque (app que cai ao abrir, WebView que
    // cai toda vez que carrega): no máximo 5 voltas sozinho em 10 min, somando todas
    // (queda, vigia, reinício). Passou disso, desiste e anota; quem reabre é alguém.
    private const val VOLTAS_MAX = 5
    private const val VOLTAS_JANELA_MS = 10 * 60_000L

    /** Conta esta volta e diz se ainda pode voltar sozinho. A atualização não entra na conta. */
    private fun podeVoltar(context: Context, motivo: String, erro: String? = null): Boolean = try {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val agora = System.currentTimeMillis()
        val recentes = prefs.getString("voltas_ms", "").orEmpty().split(',')
            .mapNotNull { it.toLongOrNull() }.filter { agora - it in 0 until VOLTAS_JANELA_MS }
        if (recentes.size >= VOLTAS_MAX) {
            anotar(context, motivo, erro, desistiu = true)
            Log.e(TAG, "desisti de voltar sozinho ($motivo): ${recentes.size} voltas em 10 min")
            false
        } else {
            prefs.edit().putString("voltas_ms", (recentes + agora).joinToString(",")).commit()
            anotar(context, motivo, erro)
            true
        }
    } catch (_: Exception) { true }

    private fun intencaoDeAbrir(context: Context, motivo: String) =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_MOTIVO, motivo)

    /** Abre a tela principal agora (receptor de "app atualizado" e vigia). */
    fun abrir(context: Context, motivo: String) {
        if (motivo == "atualizacao") anotar(context, motivo) else if (!podeVoltar(context, motivo)) return
        Log.i(TAG, "voltando ao app ($motivo), sobrepor=${Settings.canDrawOverlays(context)} quiosque=${pacoteDoQuiosque(context)}")
        try { context.startActivity(intencaoDeAbrir(context, motivo)) }
        catch (e: Exception) { Log.e(TAG, "não consegui abrir a tela ($motivo)", e) }
    }

    /**
     * Reinicia o processo do app e volta à tela principal: agenda a reabertura para
     * daqui a [atrasoMs] e mata o processo. Serve onde o processo precisa nascer de novo
     * (a libclisitef.so guarda estado) ou a tela não tem mais conserto (WebView caído).
     * Nunca passa por `stopLockTask`.
     */
    fun reiniciarProcesso(context: Context, motivo: String, atrasoMs: Long = 1_500L) {
        Log.w(TAG, "reiniciando o processo ($motivo), sobrepor=${Settings.canDrawOverlays(context)}")
        if (podeVoltar(context, motivo)) try {
            val pi = PendingIntent.getActivity(
                context, 289, intencaoDeAbrir(context, motivo),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + atrasoMs, pi)
        } catch (e: Exception) {
            Log.e(TAG, "não consegui agendar a volta ($motivo)", e)
        }
        Process.killProcess(Process.myPid())
    }

    /**
     * Uma tela do app (principal ou de ativação) já abriu neste processo. Se o vigia toca
     * e o app não tem tarefa nenhuma: com isto true, a tela saiu de propósito com o
     * processo vivo (a equipe usou "Sair do quiosque", que também fecha o app); com isto
     * false, o processo morreu e nasceu de novo só para o alarme, então o app caiu.
     */
    @Volatile var telaAbriuNesteProcesso = false

    // Alarme inexato (o Android pode atrasar até ~75% do prazo): 20 s dá a volta em
    // 20 a 35 s depois da morte do processo. Exato pediria permissão especial.
    private const val VIGIA_MS = 20_000L

    /**
     * O vigia: um alarme daqui a 20 s, empurrado para frente enquanto a tela existe.
     * Cobre o processo morto com o app na frente (queda nativa, o Android matando,
     * permissão revogada), em que nada do app roda para pedir a volta: "app died, no
     * saved state" tira a tela e o totem fica solto (provado no TT-0037). Só com o
     * quiosque da Gertec apontando para este app: totem sem quiosque segue como era.
     */
    fun vigiar(context: Context) {
        if (pacoteDoQuiosque(context) != context.packageName) return
        try {
            val pi = PendingIntent.getBroadcast(
                context, 291, Intent(context, VigiaDoQuiosque::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + VIGIA_MS, pi)
        } catch (e: Exception) { Log.w(TAG, "vigia não armou", e) }
    }

    internal fun vigiaTocou(context: Context) {
        if (pacoteDoQuiosque(context) != context.packageName) return
        // Só conta tarefa com tela viva: depois que o processo morre, o Android guarda a
        // tarefa vazia na lista de recentes (visto no TT-0037), e ela não é tela nenhuma.
        val temTela = try {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).appTasks.any { t ->
                val info = t.taskInfo
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isRunning else @Suppress("DEPRECATION") (info.numActivities > 0)
            }
        } catch (_: Exception) { true }
        when {
            temTela -> vigiar(context)
            !telaAbriuNesteProcesso -> abrir(context, "processo_morreu")
            else -> Log.i(TAG, "vigia: a tela saiu com o processo vivo (saída de propósito); não reabre")
        }
    }

    @Volatile private var guardaInstalada = false

    /**
     * O app caiu (exceção não tratada) com o quiosque ligado nele: agenda a volta e mata o
     * processo na hora. NÃO passa pelo tratador padrão do Android: no SK-210 ele abre a
     * janela "o app parou" e segura o processo vivo e travado atrás dela (até 5 min ou um
     * toque), com a tela presa e morta (achado da revisão, TT-0037 20/10). Sem quiosque, o
     * tratador padrão segue como sempre.
     */
    fun instalarGuardaDeQueda(context: Context) {
        if (guardaInstalada) return
        guardaInstalada = true
        val app = context.applicationContext
        val anterior = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, erro ->
            var comQuiosque = false
            try {
                comQuiosque = pacoteDoQuiosque(app) == app.packageName
                if (comQuiosque) {
                    Log.e(TAG, "o app caiu com o quiosque ligado", erro)
                    if (podeVoltar(app, "app_caiu", "${erro.javaClass.simpleName}: ${erro.message}")) {
                        val pi = PendingIntent.getActivity(
                            app, 290, intencaoDeAbrir(app, "app_caiu"),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                        )
                        (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                            .set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 2_000L, pi)
                    }
                }
            } catch (_: Throwable) {}
            if (comQuiosque || anterior == null) { Process.killProcess(Process.myPid()); System.exit(10) }
            else anterior.uncaughtException(thread, erro)
        }
    }
}

/** OS-289: o MDM atualizou o app por cima. O Android mata o processo e não reabre ninguém. */
class VoltaDepoisDeAtualizar : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        VoltaAoApp.abrir(context, "atualizacao")
    }
}

/** OS-289: o alarme do vigia ([VoltaAoApp.vigiar]). */
class VigiaDoQuiosque : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = VoltaAoApp.vigiaTocou(context)
}
