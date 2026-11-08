package br.com.st.totem

import android.graphics.Bitmap
import android.graphics.Color
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * OS-401: o papel do check-in com o mapa do lugar.
 *
 * O exemplo (`os401-pedido-do-mapa.json`) é o pedido que a tela manda à ponte,
 * montado com a resposta REAL da edge `totem-checkin` na bancada da OS-401
 * (`_docs/os401/bancada/bancada.ts`, check-in da família na K, poltrona K14,
 * 427 poltronas do Balé). Mudou o `DesenhoDoMapa` da edge (`_shared/caminho-da-
 * poltrona.ts`)? Atualize o exemplo e decida cada campo novo.
 *
 * O desenho roda com os gráficos de verdade do Android (Robolectric NATIVE) e o
 * papel sai em `build/os401-papel-do-mapa.png`, para ver com o olho.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapaDoCheckinTest {

    private val exemplo: String by lazy {
        javaClass.classLoader!!.getResource("os401-pedido-do-mapa.json")!!.readText()
    }

    private fun invalido(json: String): RespostaInvalida {
        try {
            LeituraDoMapa.ler(json)
        } catch (e: RespostaInvalida) {
            return e
        }
        fail("esperava RespostaInvalida")
        throw IllegalStateException()
    }

    @Test
    fun `le o pedido de verdade da tela (resposta da edge na bancada)`() {
        val m = LeituraDoMapa.ler(exemplo)
        assertEquals("1731000000000-teste", m.chave)
        val d = m.desenho
        assertEquals(2508f, d.largura)
        assertEquals(1630f, d.altura)
        assertEquals(17f, d.raio)
        assertEquals((427 - 4) * 2, d.poltronas.size)
        assertEquals(3 * 2, d.familia.size)
        assertTrue("caminho com pelo menos 4 pontos", d.caminho.size >= 8)
        assertEquals(listOf(1, 2, 3, 4), d.portas.map { it.first })
        assertEquals(3, d.porta)
        assertTrue(d.paredes.size >= 6 && d.palco.size >= 6)
        assertTrue(d.textos.any { it.texto == "PALCO" } && d.textos.any { it.texto == "K" })
        assertEquals(
            listOf("Alice através da Dança · 1ª sessão (TESTE) · 18h30", "FILEIRA K", "POLTRONA 14", "Entre pela porta 3 e siga a linha"),
            m.antes.map { it.texto }
        )
        assertEquals(listOf(true, true, true, false), m.antes.map { it.negrito })
        assertEquals(44f, m.antes[1].tamanho)
        assertEquals(1, m.depois.size)
    }

    @Test
    fun `inventario de chaves do pedido e do desenho (toda chave decidida)`() {
        val raiz = JSONObject(exemplo)
        assertEquals(setOf("chave", "desenho", "papel"), raiz.keys().asSequence().toSet())
        assertEquals(
            setOf("v", "w", "h", "r", "pts", "fam", "eu", "cam", "portas", "porta", "paredes", "palco", "txt"),
            raiz.getJSONObject("desenho").keys().asSequence().toSet()
        )
        assertEquals(setOf("antes", "depois"), raiz.getJSONObject("papel").keys().asSequence().toSet())
    }

    @Test
    fun `pedido fora do formato falha alto, com o campo`() {
        assertTrue(invalido("isto não é json").message!!.contains("ilegível"))
        assertTrue(invalido("""{"desenho":{}}""").message!!.contains("chave"))
        assertTrue(invalido("""{"chave":"x","desenho":{"v":2,"w":10,"h":10,"eu":[1,1]}}""").message!!.contains("versão"))
        assertTrue(invalido("""{"chave":"x","desenho":{"v":1,"w":10,"h":10}}""").message!!.contains("eu"))
        assertTrue(invalido("""{"chave":"x","desenho":{"v":1,"w":0,"h":10,"eu":[1,1]}}""").message!!.contains("tamanho"))
        assertTrue(invalido("""{"chave":"x","desenho":{"v":1,"w":10,"h":10,"eu":[1,1],"pts":[1,"a"]}}""").message!!.contains("pts"))
        val grande = (0 until 12_001).joinToString(",")
        assertTrue(invalido("""{"chave":"x","desenho":{"v":1,"w":10,"h":10,"eu":[1,1],"pts":[$grande]}}""").message!!.contains("grande"))
    }

    @Test
    fun `campo nulo nao vira a palavra null, e sem papel nem porta tambem desenha`() {
        val m = LeituraDoMapa.ler("""{"chave":"x","desenho":{"v":1,"w":100,"h":60,"eu":[50,30],"porta":null},"papel":{"antes":[{"t":null,"tam":20}]}}""")
        assertNull(m.desenho.porta)
        assertEquals(0, m.antes.size)
        val bmp = DesenhistaDoMapa.desenhar(m)
        assertEquals(DesenhistaDoMapa.LARGURA, bmp.width)
    }

    @Test
    fun `o papel inteiro sai num desenho de 384 de largura, fundo branco, com o mapa e o texto`() {
        val m = LeituraDoMapa.ler(exemplo)
        val bmp = DesenhistaDoMapa.desenhar(m)
        assertEquals(384, bmp.width)
        // Texto (≈ 175) + mapa (364 × 1630/2508 ≈ 237) + rodapé + folga do corte.
        assertTrue("altura ${bmp.height}", bmp.height in 420..620)
        // Fundo branco de verdade (transparente sairia preto no térmico).
        assertEquals(Color.WHITE, bmp.getPixel(1, 1))
        assertEquals(Color.WHITE, bmp.getPixel(383, bmp.height - 2))
        // Tem tinta no mapa (meio do papel) e no texto (em cima).
        assertTrue("sem tinta no texto", tinta(bmp, 0, 30) > 300)
        assertTrue("sem tinta no mapa", tinta(bmp, 200, 400) > 2000)
        val saida = File("build/os401-papel-do-mapa.png")
        saida.parentFile?.mkdirs()
        saida.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("papel do mapa: ${saida.absolutePath} (${bmp.width}x${bmp.height})")
    }

    @Test
    fun `o desenho fica pronto em menos de meio segundo`() {
        val m = LeituraDoMapa.ler(exemplo)
        DesenhistaDoMapa.desenhar(m) // aquece
        val inicio = System.nanoTime()
        DesenhistaDoMapa.desenhar(m)
        val ms = (System.nanoTime() - inicio) / 1_000_000
        println("desenho do mapa: $ms ms")
        assertTrue("levou $ms ms", ms < 500)
    }

    private fun tinta(bmp: Bitmap, y0: Int, y1: Int): Int {
        var n = 0
        for (y in y0 until minOf(y1, bmp.height)) for (x in 0 until bmp.width) {
            val p = bmp.getPixel(x, y)
            if (Color.red(p) < 128) n++
        }
        return n
    }

    @Test
    fun `papel velho e descartado, mas a fila da propria familia nao conta (revisao 2)`() {
        // Sem papel saindo: conta do pedido.
        assertTrue(!PrazoDoMapa.venceu(pedidoEmMs = 1_000, ultimoPapelSaiuEmMs = 0, agoraMs = 11_000))
        assertTrue(PrazoDoMapa.venceu(pedidoEmMs = 1_000, ultimoPapelSaiuEmMs = 0, agoraMs = 11_001))
        // Papel atrás de papel que acabou de sair: conta do fim do anterior.
        assertTrue(!PrazoDoMapa.venceu(pedidoEmMs = 1_000, ultimoPapelSaiuEmMs = 20_000, agoraMs = 21_000))
    }

    @Test
    fun `familia de 8 tocando sem esperar, nenhum papel e descartado (a regra da revisao 1 descartaria)`() {
        // Toque a cada 1 s, cada papel leva 3 s na impressora (pior que o ingresso de 3,6 s não faz diferença).
        val toque = 1_000L
        val papel = 3_000L
        var fimAnterior = 0L
        var descartadosAgora = 0
        var descartadosPelaRegraVelha = 0
        for (k in 0 until 8) {
            val pedido = k * toque
            val comeca = maxOf(pedido, fimAnterior)
            if (PrazoDoMapa.venceu(pedido, fimAnterior, comeca)) descartadosAgora++
            if (comeca - pedido > PrazoDoMapa.LIMITE_MS) descartadosPelaRegraVelha++
            fimAnterior = comeca + papel
        }
        assertEquals(0, descartadosAgora)
        assertTrue("a regra da revisão 1 descartava papel bom: $descartadosPelaRegraVelha", descartadosPelaRegraVelha > 0)
    }

    @Test
    fun `sem papel, pedidos na fila atras de papel que falhou vencem quando a bobina volta`() {
        // Último papel saiu em 0; três pedidos em 1 s, 2 s e 3 s; a impressora fica sem papel e
        // cada um falha depois de 12 s esperando. A bobina volta em 30 s: o 3º (pedido em 3 s)
        // está esperando e a impressora fica pronta em 31 s: vence (28 s de espera), não sai.
        assertTrue(PrazoDoMapa.venceu(pedidoEmMs = 3_000, ultimoPapelSaiuEmMs = 0, agoraMs = 31_000))
    }

    @Test
    fun `o gerente da impressora descarta pelo prazo antes de tentar imprimir`() {
        val m = LeituraDoMapa.ler(exemplo)
        val gerente = PrinterManager(RuntimeEnvironment.getApplication())
        val agora = 50_000L
        var erro: String? = null
        var saiu = false
        // Pedido de 11 s atrás, nenhum papel saindo (impressora sem papel): nem tenta imprimir.
        gerente.ultimoPapelSaiuEmMs = 0L
        gerente.imprimirMapaDoCheckin(m, pedidoEmMs = agora - 11_000, onSuccess = { saiu = true }, onError = { erro = it }, relogio = { agora })
        assertTrue(!saiu)
        assertTrue("erro: $erro", erro!!.startsWith("[outro] mapa descartado antes de começar: 11.0 s de espera"))
        assertEquals(MotivoFalhaImpressao.OUTRO, MotivoFalhaImpressao.de(erro))
        // O mesmo pedido de 11 s atrás, mas o papel anterior da família saiu há 1 s: segue
        // para a impressora (aqui não há impressora: o erro é outro).
        erro = null
        gerente.ultimoPapelSaiuEmMs = agora - 1_000
        gerente.imprimirMapaDoCheckin(m, pedidoEmMs = agora - 11_000, onSuccess = { saiu = true }, onError = { erro = it }, relogio = { agora })
        assertTrue("erro: $erro", erro!!.contains("Impressora nao inicializada"))
    }
}
