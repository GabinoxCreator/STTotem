package br.com.st.totem

/**
 * Encaixe de texto na largura da ficha (OS-199, 08/10/2026).
 *
 * CÓPIA FIEL do `EncaixeDeTexto.kt` do app da maquininha (STSmartPOS), trazida na
 * OS-294 (26/10/2026) para a ficha do totem quebrar o nome do produto igual à da
 * maquininha. Mudou lá? Mudar aqui também, senão as duas fichas se separam de novo.
 *
 * Até a 1.58 o nome do produto saía cortado em 22 letras e desenhado numa letra
 * de 40px que não cabia nos 384px da bobina: "Stella Pure Gold Long Neck" virava
 * "tella Pure Gold Long", comido nas duas beiradas. Agora o texto nunca é
 * cortado: primeiro tenta uma linha diminuindo a letra até um piso, depois duas
 * linhas quebradas por palavra (a quebra mais equilibrada), diminuindo a letra
 * até o menor tamanho. Se nem assim couber, quebra em quantas linhas precisar no
 * menor tamanho, e só parte uma palavra pelo meio se ela sozinha não couber.
 *
 * Conta pura, sem Android: quem mede a largura é `mede(texto, tamanho)`, para o
 * teste usar uma régua falsa e o app usar o Paint de verdade.
 */
internal data class TextoEncaixado(val linhas: List<String>, val tamanho: Float)

internal object EncaixeDeTexto {

    private const val PASSO = 2f

    fun encaixar(
        texto: String,
        largura: Float,
        maior: Float,
        menorNumaLinha: Float,
        menor: Float,
        maxLinhas: Int,
        mede: (String, Float) -> Float
    ): TextoEncaixado {
        val palavras = texto.trim().split(' ', '\t', '\n').filter { it.isNotEmpty() }
        if (palavras.isEmpty()) return TextoEncaixado(listOf(""), maior)
        val inteiro = palavras.joinToString(" ")

        var tamanho = maior
        while (tamanho >= menorNumaLinha) {
            if (mede(inteiro, tamanho) <= largura) return TextoEncaixado(listOf(inteiro), tamanho)
            tamanho -= PASSO
        }

        if (maxLinhas >= 2 && palavras.size >= 2) {
            tamanho = maior
            while (tamanho >= menor) {
                val duas = emDuasLinhas(palavras, largura, tamanho, mede)
                if (duas != null) return TextoEncaixado(duas, tamanho)
                tamanho -= PASSO
            }
        }

        return TextoEncaixado(quantasPrecisar(palavras, largura, menor, mede), menor)
    }

    /** A quebra em duas linhas em que a linha mais larga é a menor possível, ou null. */
    private fun emDuasLinhas(
        palavras: List<String>,
        largura: Float,
        tamanho: Float,
        mede: (String, Float) -> Float
    ): List<String>? {
        var melhor: List<String>? = null
        var melhorLargura = Float.MAX_VALUE
        for (corte in 1 until palavras.size) {
            val primeira = palavras.subList(0, corte).joinToString(" ")
            val segunda = palavras.subList(corte, palavras.size).joinToString(" ")
            val maisLarga = maxOf(mede(primeira, tamanho), mede(segunda, tamanho))
            if (maisLarga <= largura && maisLarga < melhorLargura) {
                melhor = listOf(primeira, segunda)
                melhorLargura = maisLarga
            }
        }
        return melhor
    }

    /** Enche cada linha com o que couber; palavra maior que a linha é partida por letra. */
    private fun quantasPrecisar(
        palavras: List<String>,
        largura: Float,
        tamanho: Float,
        mede: (String, Float) -> Float
    ): List<String> {
        val linhas = mutableListOf<String>()
        var atual = ""
        for (palavra in palavras) {
            val junto = if (atual.isEmpty()) palavra else "$atual $palavra"
            if (mede(junto, tamanho) <= largura) {
                atual = junto
                continue
            }
            if (atual.isNotEmpty()) linhas += atual
            atual = ""
            var resto = palavra
            while (mede(resto, tamanho) > largura && resto.length > 1) {
                var n = resto.length - 1
                while (n > 1 && mede(resto.substring(0, n), tamanho) > largura) n--
                linhas += resto.substring(0, n)
                resto = resto.substring(n)
            }
            atual = resto
        }
        if (atual.isNotEmpty()) linhas += atual
        return linhas
    }
}
