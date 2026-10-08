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
 * ## Fila vazia, não número do corte (OS-206, 08/10/2026)
 * A primeira versão esperava a confirmação do CORTE. No SK-210 ela nunca chega:
 * o serviço da impressora (`TPW-PrinterBinder`) recusa `printRuiQueue` enquanto
 * ainda imprime (`isRuiPrintOver: false`), os pedidos seguintes entram na
 * impressão que está rodando e só ela avisa, com o número DELA; a EasyLayer faz o
 * corte no fim dessa impressão (corte pendente). Toda ficha saía e virava falha
 * 25 s depois (logcat do TT-0038, 08/10). Mandar um pedido de cada vez (1.36)
 * fez os números baterem, mas a EasyLayer passa a FECHAR a impressora a cada
 * pedido e a cortar na hora, e no TT-0040 o ingresso saiu cortado no começo do QR.
 *
 * Por isso a ficha continua indo inteira para a fila, como sempre foi, e o
 * `PrinterManager` espera a FILA DA EASYLAYER esvaziar com o corte feito
 * ([FilaDaImpressora]), com `esperarAte`. Erro de QUALQUER pedido desde o
 * `abrir()` derruba o trabalho.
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
    fun esperar(numero: Int, prazoMs: Long): Resultado =
        esperarAte(prazoMs) { numero in confirmados }

    /**
     * Espera [pronto] ficar verdadeiro por até [prazoMs], olhando de novo a cada
     * confirmação da impressora e a cada [intervaloMs]. Erro ganha de tudo. OS-206.
     */
    fun esperarAte(prazoMs: Long, intervaloMs: Long = 50L, pronto: () -> Boolean): Resultado {
        synchronized(trava) {
            val limite = relogio() + prazoMs
            while (true) {
                primeiroErro?.let { return Resultado.Falhou(it) }
                if (pronto()) return Resultado.Confirmado
                val falta = limite - relogio()
                if (falta <= 0) return Resultado.SemResposta(prazoMs)
                trava.wait(minOf(falta, intervaloMs))
            }
        }
    }
}
