package br.com.st.totem

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONArray
import org.json.JSONObject

/**
 * O papel do check-in com o mapa do lugar (OS-401, 07/11/2026, Balé da Bruna).
 *
 * ## O que é
 * Depois de liberar a entrada, a tela de check-in (`TotemCheckin.tsx`, totem-web)
 * mostra o mapa do teatro com a poltrona marcada e a linha da porta até ela, e
 * pede ao app, pela ponte (`AndroidBridge.imprimirMapaDoCheckin`), o MESMO mapa
 * no papel. Quem monta o desenho é a edge `totem-checkin` (`_shared/caminho-da-
 * poltrona.ts`): o app só lê e desenha. Nada de pessoa vem no desenho: só números,
 * as letras das fileiras, "PALCO" e as linhas de texto do papel (evento, fileira,
 * poltrona, porta), que também vêm prontas da edge (texto muda sem APK novo).
 *
 * ## Por que direto, sem a fila de impressão
 * Check-in não é venda: não tem pedido nem `print_jobs`. Pela fila a família
 * esperaria a busca de 2 s a cada pessoa. Aqui o papel entra no mesmo
 * `printExecutor` da fila (uma ficha por vez, nunca duas ao mesmo tempo) e segue
 * as mesmas regras de impressão: impressora conferida antes, a ficha inteira na
 * fila, corte, e só conta como impressa quando a impressora confirma
 * (`confirmarFicha`). O resultado volta à tela no evento `checkin-mapa-impressao`.
 *
 * ## O desenho
 * Com `Canvas`, sem HTML: o papel inteiro é um desenho de 384 pontos de largura
 * (texto em cima, mapa, texto embaixo), pronto em milissegundos. Papel térmico
 * não tem cinza: as poltronas viram pontinhos, as da família um anel, a da pessoa
 * um alvo cheio, e a porta do caminho um círculo cheio com o número em branco.
 * O formato espelha o `DesenhoDoMapa` da edge (mudou lá, muda aqui e no teste).
 */

data class LinhaDoPapel(val texto: String, val tamanho: Float, val negrito: Boolean)

data class TextoDoMapa(val texto: String, val x: Float, val y: Float, val tamanho: Float)

class DesenhoDoMapa(
    val largura: Float,
    val altura: Float,
    val raio: Float,
    /** pares x,y */
    val poltronas: FloatArray,
    val familia: FloatArray,
    val euX: Float,
    val euY: Float,
    val caminho: FloatArray,
    /** (número, x, y) */
    val portas: List<Triple<Int, Float, Float>>,
    val porta: Int?,
    val paredes: FloatArray,
    val palco: FloatArray,
    val textos: List<TextoDoMapa>,
)

class MapaParaImprimir(
    /** Muda a cada pessoa: a tela casa a resposta com o check-in certo. */
    val chave: String,
    val desenho: DesenhoDoMapa,
    val antes: List<LinhaDoPapel>,
    val depois: List<LinhaDoPapel>,
)

object LeituraDoMapa {

    private const val NUMEROS_MAX = 12_000
    private const val TEXTOS_MAX = 120
    private const val LINHAS_MAX = 10
    private const val LINHA_MAX = 120

    /** Lê o pedido da tela. Qualquer coisa fora do formato: [RespostaInvalida] com o campo. */
    fun ler(json: String): MapaParaImprimir {
        val raiz = try { JSONObject(json) } catch (e: Exception) { throw RespostaInvalida("mapa: JSON ilegível") }
        val chave = raiz.texto("chave")?.take(80) ?: throw RespostaInvalida("mapa: sem chave")
        val d = raiz.optJSONObject("desenho") ?: throw RespostaInvalida("mapa: sem desenho")
        if (d.inteiro("v") != 1) throw RespostaInvalida("mapa: versão do desenho")
        val w = d.decimal("w")?.toFloat() ?: throw RespostaInvalida("mapa: w")
        val h = d.decimal("h")?.toFloat() ?: throw RespostaInvalida("mapa: h")
        if (w !in 10f..20_000f || h !in 10f..20_000f) throw RespostaInvalida("mapa: tamanho fora do esperado")
        val eu = numeros(d, "eu", obrigatorio = true)
        if (eu.size != 2) throw RespostaInvalida("mapa: eu")
        val portas = numeros(d, "portas")
        val textos = d.optJSONArray("txt") ?: JSONArray()
        val papel = raiz.optJSONObject("papel") ?: JSONObject()
        return MapaParaImprimir(
            chave = chave,
            desenho = DesenhoDoMapa(
                largura = w,
                altura = h,
                raio = d.decimal("r")?.toFloat()?.coerceIn(1f, 200f) ?: 17f,
                poltronas = numeros(d, "pts"),
                familia = numeros(d, "fam"),
                euX = eu[0],
                euY = eu[1],
                caminho = numeros(d, "cam"),
                portas = (0 until portas.size / 3).map { i -> Triple(portas[i * 3].toInt(), portas[i * 3 + 1], portas[i * 3 + 2]) },
                porta = d.inteiro("porta"),
                paredes = numeros(d, "paredes"),
                palco = numeros(d, "palco"),
                textos = (0 until minOf(textos.length(), TEXTOS_MAX)).mapNotNull { i ->
                    val t = textos.optJSONArray(i) ?: return@mapNotNull null
                    val s = t.textoNa(0)?.let(::limpar)?.take(12) ?: return@mapNotNull null
                    TextoDoMapa(s, t.optDouble(1).toFloat(), t.optDouble(2).toFloat(), t.optDouble(3, 30.0).toFloat())
                        .takeIf { it.x.isFinite() && it.y.isFinite() && it.tamanho.isFinite() }
                },
            ),
            antes = linhas(papel.optJSONArray("antes")),
            depois = linhas(papel.optJSONArray("depois")),
        )
    }

    private fun numeros(o: JSONObject, campo: String, obrigatorio: Boolean = false): FloatArray {
        val a = o.optJSONArray(campo) ?: if (obrigatorio) throw RespostaInvalida("mapa: $campo") else return FloatArray(0)
        if (a.length() > NUMEROS_MAX) throw RespostaInvalida("mapa: $campo grande demais")
        return FloatArray(a.length()) { i ->
            val v = a.optDouble(i)
            if (!v.isFinite()) throw RespostaInvalida("mapa: $campo[$i]")
            v.toFloat()
        }
    }

    private fun linhas(a: JSONArray?): List<LinhaDoPapel> {
        if (a == null) return emptyList()
        return (0 until minOf(a.length(), LINHAS_MAX)).mapNotNull { i ->
            val l = a.optJSONObject(i) ?: return@mapNotNull null
            val t = l.texto("t")?.let(::limpar)?.take(LINHA_MAX)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            LinhaDoPapel(t, (l.decimal("tam")?.toFloat() ?: 20f).coerceIn(10f, 60f), l.logico("b") ?: false)
        }
    }

    /** Tira quebra de linha e caractere de controle (o resto, inclusive acento, o Canvas desenha). */
    private fun limpar(s: String): String = s.filter { it >= ' ' }.replace(Regex("\\s+"), " ").trim()
}

/**
 * Papel que chegaria à impressora tarde demais é descartado (OS-401, revisões 1 e 2).
 *
 * Sem papel, cada pedido espera a impressora (até 12 s) na fila do `printExecutor`;
 * quando trocam a bobina, sairiam de uma vez mapas de famílias que já foram embora,
 * e a família da vez pegaria o papel de outra poltrona. Por isso há um limite.
 *
 * Mas a fila da PRÓPRIA família não pode contar (revisão 2): numa família que toca
 * "Sim, próximo" sem esperar, o papel k espera os k anteriores saírem, e numa
 * família de 8 a soma passa de 10 s com a família ainda na frente do totem. Então os
 * [LIMITE_MS] contam do mais tarde entre o pedido e o fim do último papel que SAIU
 * da impressora: papel atrás de papel que está saindo nunca vence; papel atrás de
 * papel que falhou (sem papel) conta do pedido e vence.
 *
 * Relógio: `SystemClock.elapsedRealtime()` nas duas pontas (o relógio de parede pula
 * quando o totem acerta a hora).
 */
object PrazoDoMapa {
    const val LIMITE_MS = 10_000L

    /** De quando conta a espera deste papel. */
    fun referencia(pedidoEmMs: Long, ultimoPapelSaiuEmMs: Long): Long = maxOf(pedidoEmMs, ultimoPapelSaiuEmMs)

    fun venceu(pedidoEmMs: Long, ultimoPapelSaiuEmMs: Long, agoraMs: Long): Boolean =
        agoraMs - referencia(pedidoEmMs, ultimoPapelSaiuEmMs) > LIMITE_MS

    fun conferir(pedidoEmMs: Long, ultimoPapelSaiuEmMs: Long, agoraMs: Long, onde: String) {
        if (venceu(pedidoEmMs, ultimoPapelSaiuEmMs, agoraMs)) {
            val esperou = agoraMs - referencia(pedidoEmMs, ultimoPapelSaiuEmMs)
            throw FalhaImpressao(
                MotivoFalhaImpressao.OUTRO,
                "mapa descartado $onde: ${esperou / 100 / 10.0} s de espera (limite ${LIMITE_MS / 1000} s)"
            )
        }
    }
}

/** Desenha o papel inteiro (texto, mapa, texto) num bitmap da largura do papel. */
object DesenhistaDoMapa {

    const val LARGURA = 384
    private const val MARGEM = 10f
    /** Folga antes do corte (a lâmina não raspa a última linha, OS-250): 3 mm = 24 pontos. */
    private const val FOLGA_DO_CORTE = 24

    fun desenhar(mapa: MapaParaImprimir): Bitmap {
        val util = LARGURA - 2 * MARGEM
        val antes = mapa.antes.map { layout(it, util) }
        val depois = mapa.depois.map { layout(it, util) }
        val d = mapa.desenho
        val escala = util / d.largura
        val alturaDoMapa = d.altura * escala
        val espaco = 8f
        val altura = (4f + antes.sumOf { it.height.toDouble() }.toFloat() + espaco * antes.size +
            alturaDoMapa + espaco + depois.sumOf { it.height.toDouble() }.toFloat() + espaco * depois.size +
            FOLGA_DO_CORTE).toInt()

        val bmp = Bitmap.createBitmap(LARGURA, altura, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE) // papel térmico: fundo branco de verdade (transparente sairia preto)
        var y = 4f
        for (l in antes) {
            c.save(); c.translate(MARGEM, y); l.draw(c); c.restore()
            y += l.height + espaco
        }
        c.save()
        c.translate(MARGEM, y)
        c.scale(escala, escala)
        mapaNoCanvas(c, d, escala)
        c.restore()
        y += alturaDoMapa + espaco
        for (l in depois) {
            c.save(); c.translate(MARGEM, y); l.draw(c); c.restore()
            y += l.height + espaco
        }
        return bmp
    }

    private fun layout(l: LinhaDoPapel, largura: Float): StaticLayout {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = l.tamanho
            typeface = Typeface.create(Typeface.DEFAULT, if (l.negrito) Typeface.BOLD else Typeface.NORMAL)
        }
        return StaticLayout.Builder.obtain(l.texto, 0, l.texto.length, p, largura.toInt())
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .build()
    }

    /** O mapa nas coordenadas do desenho (o canvas já está escalado). `escala` converte pontos do papel. */
    private fun mapaNoCanvas(c: Canvas, d: DesenhoDoMapa, escala: Float) {
        val px = { pontosDoPapel: Float -> pontosDoPapel / escala }
        val traco = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
        val cheio = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.FILL }
        val branco = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }

        if (d.paredes.size >= 6) c.drawPath(poligono(d.paredes), Paint(traco).apply { strokeWidth = px(2f) })
        if (d.palco.size >= 6) {
            // Sem cinza no térmico: o palco vai riscado.
            val palco = poligono(d.palco)
            c.save()
            c.clipPath(palco)
            val risco = Paint(traco).apply { strokeWidth = px(0.8f) }
            var x = -d.altura
            while (x < d.largura + d.altura) { c.drawLine(x, 0f, x + d.altura, d.altura, risco); x += px(5f) }
            c.restore()
            c.drawPath(palco, Paint(traco).apply { strokeWidth = px(1.5f) })
        }
        for (t in d.textos) {
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                // No papel: "PALCO" com 14 pontos e as letras das fileiras com 8.
                textSize = if (t.texto == "PALCO") px(14f) else px(8f)
            }
            if (t.texto == "PALCO") {
                val w = p.measureText(t.texto) / 2 + px(4f)
                c.drawRect(t.x - w, t.y - px(9f), t.x + w, t.y + px(9f), branco)
            }
            c.drawText(t.texto, t.x, t.y - (p.ascent() + p.descent()) / 2, p)
        }
        // As outras poltronas: pontinho.
        val ponto = px(1.5f)
        for (i in 0 until d.poltronas.size / 2) c.drawCircle(d.poltronas[i * 2], d.poltronas[i * 2 + 1], ponto, cheio)
        // A família: anel.
        val anel = Paint(traco).apply { strokeWidth = px(1.3f) }
        for (i in 0 until d.familia.size / 2) c.drawCircle(d.familia[i * 2], d.familia[i * 2 + 1], px(3.6f), anel)
        // O caminho: linha grossa com borda branca (passa limpa por cima dos pontinhos).
        if (d.caminho.size >= 4) {
            val linha = Path().apply {
                moveTo(d.caminho[0], d.caminho[1])
                for (i in 1 until d.caminho.size / 2) lineTo(d.caminho[i * 2], d.caminho[i * 2 + 1])
            }
            c.drawPath(linha, Paint(traco).apply { color = Color.WHITE; strokeWidth = px(6.5f) })
            c.drawPath(linha, Paint(traco).apply { strokeWidth = px(3.2f) })
        }
        // As portas: círculo com o número; a do caminho, cheia.
        for ((n, x, y) in d.portas) {
            val sua = n == d.porta
            c.drawCircle(x, y, px(8.5f), if (sua) cheio else branco)
            c.drawCircle(x, y, px(8.5f), Paint(traco).apply { strokeWidth = px(1.4f) })
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (sua) Color.WHITE else Color.BLACK
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textSize = px(11f)
            }
            c.drawText(n.toString(), x, y - (p.ascent() + p.descent()) / 2, p)
        }
        // A poltrona da pessoa: alvo (anel, branco, miolo cheio).
        c.drawCircle(d.euX, d.euY, px(8f), cheio)
        c.drawCircle(d.euX, d.euY, px(5.6f), branco)
        c.drawCircle(d.euX, d.euY, px(3.8f), cheio)
    }

    private fun poligono(a: FloatArray) = Path().apply {
        moveTo(a[0], a[1])
        for (i in 1 until a.size / 2) lineTo(a[i * 2], a[i * 2 + 1])
        close()
    }
}
