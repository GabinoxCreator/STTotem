package br.com.st.totem

/**
 * Espera a impressora CONFIRMAR o que foi mandado para ela.
 *
 * ## Por que existe (OS-161, 07/10/2026)
 * A EasyLayer (SDK da impressora do SK-210) trabalha por FILA: `printHtml`,
 * `printImage`, `scrollPaper` e `cutPaper` só enfileiram um pedido e devolvem o
 * número dele na hora. Quem diz se o pedido saiu no papel é o `Printer.Listener`,
 * depois: `onPrinterSuccessful(número)` ou `onPrinterError(erro com o número)`
 * (conferido no SDK decompilado: `Printer.processRequest` → `AidlPrinterListener`).
 *
 * O app conferia só `getStatus()`, que fica OK enquanto a ficha ainda nem foi
 * desenhada (o `printHtml` desenha em segundo plano), e respondia "impresso" ao
 * servidor antes de a impressora terminar. O erro que a impressora mandava ia só
 * para o logcat. Foi assim que o Totem 0019 do Made registrou 13 fichas como
 * impressas em 28/09 sem sair nenhuma, e duas fichas do Deixa Rolar (03/10)
 * ficaram "impressas" sem chegar ao cliente.
 *
 * ## Um pedido de cada vez (OS-206, 08/10/2026)
 * A primeira versão esperava só a confirmação do CORTE, com os pedidos da ficha
 * todos enfileirados juntos. No SK-210 (TT-0038, app 1.34) a confirmação do
 * corte nunca chegava: toda ficha saía, cortada, e o app marcava falha 25 s
 * depois, uma ficha por vez. O logcat mostrou o porquê: o serviço da impressora
 * (`TPW-PrinterBinder`) RECUSA `printRuiQueue` enquanto ainda imprime
 * (`isRuiPrintOver: false`). O desenho entra na impressão que está rodando e só
 * ela avisa, com o número DELA. O corte vira um "corte pendente" que a EasyLayer
 * faz no fim dessa impressão, e o aviso sai com o número do avanço de papel, não
 * com o do corte. A EasyLayer não espera de verdade entre um pedido e outro (a
 * marca de "terminou" dela só é zerada quando o desenho do HTML ainda não ficou
 * pronto), por isso a fila inteira chegava ao serviço de uma vez.
 *
 * Por isso o `PrinterManager` manda UM pedido e espera a confirmação dele antes
 * do próximo: com o serviço parado, cada pedido roda sozinho e avisa com o
 * próprio número. O `cutPaper` são dois pedidos (avanço de 1 linha + corte, com
 * números seguidos); o aviso pode vir com qualquer um dos dois, e vem depois do
 * corte feito.
 *
 * ## Como usar
 * `abrir()` no começo de cada trabalho. Para cada pedido: `novaEtapa()` ANTES de
 * mandar (esquece números velhos, que a EasyLayer reaproveita) e depois
 * `esperar(números, prazo)`. Um erro de QUALQUER pedido desde o `abrir()` derruba
 * o trabalho.
 *
 * Esperar cada pedido também protege de um defeito do próprio SDK: ele
 * reaproveita números enquanto a fila ainda tem coisa, e um número repetido
 * SUBSTITUI o pedido que estava na fila. Com a fila vazia a cada pedido, isso
 * não acontece.
 *
 * Sem dependência de Android: testado em `ConfirmacaoImpressoraTest`.
 */
class ConfirmacaoImpressora(
    private val relogio: () -> Long = { System.currentTimeMillis() }
) {

    sealed class Resultado {
        object Confirmado : Resultado()
        data class Falhou(val causa: String) : Resultado()
        data class SemResposta(val prazoMs: Long) : Resultado()
    }

    private val trava = Object()
    private val confirmados = HashSet<Int>()
    private var primeiroErro: String? = null
    private var aberto = false

    /** Começa um trabalho: esquece tudo o que chegou antes. */
    fun abrir() {
        synchronized(trava) {
            confirmados.clear()
            primeiroErro = null
            aberto = true
        }
    }

    /**
     * Antes de mandar um pedido: esquece as confirmações de antes. A EasyLayer
     * reaproveita números, e um aviso velho com o mesmo número não pode liberar
     * o pedido novo. Erro guardado continua valendo.
     */
    fun novaEtapa() {
        synchronized(trava) {
            confirmados.clear()
        }
    }

    /** Fecha o trabalho: o que chegar depois (atrasado) é ignorado. */
    fun fechar() {
        synchronized(trava) {
            aberto = false
            confirmados.clear()
            primeiroErro = null
        }
    }

    /** `Printer.Listener.onPrinterSuccessful`. */
    fun aoConfirmar(numero: Int) {
        synchronized(trava) {
            if (!aberto) return
            confirmados.add(numero)
            trava.notifyAll()
        }
    }

    /** `Printer.Listener.onPrinterError`. Guarda o PRIMEIRO erro do trabalho. */
    fun aoFalhar(numero: Int, causa: String?) {
        synchronized(trava) {
            if (!aberto) return
            if (primeiroErro == null) {
                val texto = causa?.trim().takeUnless { it.isNullOrEmpty() } ?: "sem descrição"
                primeiroErro = "pedido $numero: $texto"
            }
            trava.notifyAll()
        }
    }

    /**
     * Espera a confirmação do pedido [numero] por até [prazoMs].
     * Erro de qualquer pedido do trabalho ganha da confirmação.
     */
    fun esperar(numero: Int, prazoMs: Long): Resultado = esperar(setOf(numero), prazoMs)

    /** Espera a confirmação de QUALQUER um dos [numeros] (o corte avisa por um de dois). */
    fun esperar(numeros: Set<Int>, prazoMs: Long): Resultado {
        synchronized(trava) {
            val limite = relogio() + prazoMs
            while (true) {
                primeiroErro?.let { return Resultado.Falhou(it) }
                if (numeros.any { it in confirmados }) return Resultado.Confirmado
                val falta = limite - relogio()
                if (falta <= 0) return Resultado.SemResposta(prazoMs)
                trava.wait(falta)
            }
        }
    }
}
