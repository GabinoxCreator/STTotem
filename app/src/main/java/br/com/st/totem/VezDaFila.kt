package br.com.st.totem

/**
 * De quem é a vez na fila de impressão do totem.
 *
 * ## Por que existe (OS-252, 21/10/2026)
 * A busca da fila roda a cada 2 s sem esperar a anterior voltar. Na rede do evento
 * uma busca pode levar mais de 2 s: duas se cruzavam, as duas achavam a fila livre,
 * e o cronômetro de 57 s do primeiro trabalho ficava sem dono. Ele disparava depois
 * de a ficha ter saído e mandava "failed" para um trabalho já "printed" (Made, 4 jobs
 * na semana de 10/10 e 9 na noite de 19/10, todos com a ficha impressa em ~5 s).
 *
 * Aqui:
 * - só uma busca por vez, e nenhuma enquanto há trabalho em mão;
 * - cada trabalho tem UM desfecho: o primeiro entre impressora (deu certo ou erro) e
 *   cronômetro vale; o que chegar depois, ou de outro trabalho, é ignorado;
 * - a fila só fica livre quando o servidor recebeu o desfecho (ou desistiu de
 *   receber), e só pelo próprio trabalho.
 *
 * Sem dependência de Android: testado em `VezDaFilaTest`.
 */
class VezDaFila(
    private val relogio: () -> Long = { System.currentTimeMillis() },
    /** Busca sem resposta há mais que isso conta como perdida (revisão 1 da OS-252). */
    private val buscaPerdidaMs: Long = 30_000L
) {

    private var buscaAtual = 0
    private var buscaComecouEm = 0L
    private var buscando = false
    private var jobEmMao: String? = null
    private var desfechoDado = false

    /**
     * Livre para buscar? Devolve o número da busca (para [assumir] / [buscaSemTrabalho])
     * ou 0 se não pode. Uma busca que nunca respondeu não prende a fila: passado
     * [buscaPerdidaMs], ela é esquecida e a resposta atrasada dela é ignorada.
     */
    @Synchronized
    fun comecarBusca(): Int {
        if (jobEmMao != null) return 0
        if (buscando && relogio() - buscaComecouEm < buscaPerdidaMs) return 0
        buscaAtual += 1
        buscando = true
        buscaComecouEm = relogio()
        return buscaAtual
    }

    /** A busca [busca] voltou vazia ou com erro. */
    @Synchronized
    fun buscaSemTrabalho(busca: Int) {
        if (busca == buscaAtual) buscando = false
    }

    /** A busca [busca] voltou com [jobId]: ele passa a ser o trabalho em mão. */
    @Synchronized
    fun assumir(busca: Int, jobId: String): Boolean {
        if (busca != buscaAtual || !buscando || jobEmMao != null) return false
        buscando = false
        jobEmMao = jobId
        desfechoDado = false
        return true
    }

    /**
     * Trabalho que não passa pela busca (ficha impressa que o servidor ainda não
     * recebeu). Só com a fila livre.
     */
    @Synchronized
    fun assumirSemBusca(jobId: String): Boolean {
        if (buscando || jobEmMao != null) return false
        jobEmMao = jobId
        desfechoDado = true
        return true
    }

    /**
     * Impressora ou cronômetro dizendo como [jobId] terminou. `true` só para o
     * primeiro desfecho do trabalho em mão: quem recebe `true` avisa o servidor.
     */
    @Synchronized
    fun darDesfecho(jobId: String): Boolean {
        if (jobEmMao != jobId || desfechoDado) return false
        desfechoDado = true
        return true
    }

    /** O servidor recebeu (ou desistimos de avisar): a fila fica livre. */
    @Synchronized
    fun liberar(jobId: String) {
        if (jobEmMao != jobId) return
        jobEmMao = null
        desfechoDado = false
    }

    @Synchronized
    fun trabalhoEmMao(): String? = jobEmMao
}
