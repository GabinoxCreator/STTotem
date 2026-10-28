package br.com.st.totem

/**
 * Desenha o HTML da ficha ANTES de ele ir para a fila da impressora.
 *
 * ## Por que existe (OS-295, 26/10/2026)
 * O `printHtml` da EasyLayer (v2.1.7, `app/libs`) desenha o HTML numa WebView em
 * segundo plano (`Html2BitmapTask`, um `AsyncTask`) e desiste em 5 s. Quando
 * desiste, o desenho volta nulo e a própria EasyLayer derruba o app no fio
 * principal: `Printer.onHtml2BitmapCompleted` passa o nulo para
 * `PrinterUtils.applyIntensityLevel` → `Image.convertBitmapToARGB` →
 * `NullPointerException` (conferido no bytecode com `javap -p -c`). Visto no
 * TT-0037 em 21/10 06:53: o cabeçalho de um ingresso esperou mais de 5 s
 * enquanto a tela do totem carregava o cardápio logo depois de o app abrir; o
 * app caiu e ficou atrás da janela "o app parou" (`_docs/os250/logs/rodada-G.txt`).
 * Não dá para pegar esse erro do nosso lado: ele acontece dentro da EasyLayer,
 * no fio principal, depois de o `printHtml` já ter devolvido.
 *
 * Agora o app desenha o HTML ele mesmo, com a MESMA ferramenta e os MESMOS
 * ajustes que a EasyLayer usa por dentro (`Html2Bitmap` da Gertec, 384 pontos de
 * largura, letra a 150%, fundo branco, esperas de 10 ms), só que com o modo
 * estrito DESLIGADO (ligado, a página que dá sinal depois do prazo pode lançar erro
 * no fio principal) e com prazo de [PRAZO_S] s, olhando o resultado: desenho nulo vira
 * [FalhaImpressao] com motivo, nunca queda. O desenho pronto vai para a fila com
 * `printImage`, com a intensidade aplicada antes, como o `onHtml2BitmapCompleted`
 * fazia (ver `PrinterManager.desenhar` e `enfileirarDesenho`). Nada vai para a fila antes de o desenho
 * ficar pronto, então desenho que falha não deixa meia ficha no papel.
 *
 * O desenho precisa do fio principal (a WebView mora nele) e ESPERA por ele:
 * chamar daqui do fio principal travaria o app. Só o `printExecutor` chama.
 *
 * A conta (prazo, nulo, erro) não depende de Android: testada em
 * `DesenhoDaFichaTest` com um desenhista falso.
 */
class DesenhoDaFicha<T : Any>(
    /** Desenha o HTML em até `prazoS` segundos; nulo = não ficou pronto. */
    private val desenhista: (html: String, prazoS: Long) -> T?,
    /** Verdadeiro quando quem chama está no fio principal (onde o desenho travaria). */
    private val noFioPrincipal: () -> Boolean = { false },
    private val relogio: () -> Long = { System.currentTimeMillis() },
    /** O prazo em segundos; normalmente [PRAZO_S] (a bancada .teste encurta). */
    private val prazoS: () -> Long = { PRAZO_S }
) {

    /** O desenho pronto e quanto levou (vai para o log, para medir no aparelho). */
    data class Pronto<T>(val desenho: T, val levouMs: Long)

    /**
     * Desenha [html] ou lança [FalhaImpressao] com o motivo `[outro]` (a frase da
     * tela continua a de sempre, "Não foi possível imprimir."). [oQue] entra no
     * texto técnico, ex.: "cabeçalho do ingresso 1/2".
     */
    fun desenhar(html: String, oQue: String): Pronto<T> {
        if (noFioPrincipal()) {
            throw FalhaImpressao(
                MotivoFalhaImpressao.OUTRO,
                "desenho de $oQue pedido no fio principal (travaria o app)"
            )
        }
        val prazo = prazoS()
        val inicio = relogio()
        val desenho = try {
            desenhista(html, prazo)
        } catch (e: Exception) {
            throw FalhaImpressao(
                MotivoFalhaImpressao.OUTRO,
                "o desenho de $oQue deu erro: ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
            )
        }
        val levou = relogio() - inicio
        return if (desenho != null) Pronto(desenho, levou)
        else throw FalhaImpressao(
            MotivoFalhaImpressao.OUTRO,
            "o desenho de $oQue não ficou pronto em $prazo s (levou ${levou / 1000.0} s)"
        )
    }

    companion object {
        /**
         * A EasyLayer dava 5 s. Em 21/10 o cabeçalho passou disso com a tela
         * carregando o cardápio; sem a tela pesando, o ingresso inteiro saiu em
         * 3,6 s e um vale-compra se desenha em ~0,7 s (TT-0037, 26/10). 15 s cobre
         * a abertura do app e ainda cabe no cronômetro do trabalho (57 s).
         */
        const val PRAZO_S = 15L

        /**
         * SÓ no build de depuração (`br.com.st.totem.teste`), pela bancada
         * (`BancadaImpressao`, extra `prazo_desenho`): prazo curto, em segundos, para
         * forçar a falha do desenho no aparelho (0 = desiste na hora). `null` = normal.
         * O `PrinterManager` só lê isto quando `BuildConfig.DEBUG`.
         */
        @Volatile
        var prazoSoDepuracaoS: Long? = null
    }
}
