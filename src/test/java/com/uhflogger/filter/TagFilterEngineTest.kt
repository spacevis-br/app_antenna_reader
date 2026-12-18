package com.uhflogger.filter

import android.content.ContextWrapper
import com.uhflogger.model.TagRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tags sem consolidação — aqui, estacas de cerca — (pulam a Camada 2, com
 * limite de 1 leitura por EPC a cada N s)
 * e ordem por hora do que a Camada 2 solta. Roda o TagFilterEngine de verdade;
 * o Room não existe no JVM, então a persistência falha em silêncio (try/catch
 * do próprio motor) — o que se testa aqui é só a decisão de cada leitura.
 */
class TagFilterEngineTest {

    private val l1 = "00001000000XXXXX,0000000000000000000XXXXX,00760000000XXXXX"
    private val cerca = "AAAA0000XXXXXXXX"           // fora da Camada 1 de propósito
    private val estaca1 = "AAAA000000000001"
    private val estaca2 = "AAAA000000000002"
    private val boi1 = "0076000000012345"
    private val boi2 = "0076000000099999"

    private fun engine(
        fence: String = cerca, intervalMs: Long = 1_000L,
        filterOn: Boolean = true, l1On: Boolean = true, l2On: Boolean = true, windowMs: Long = 10 * 60_000L,
    ) = TagFilterEngine(object : ContextWrapper(null) {}).apply {
        start(TagFilterEngine.Config(filterOn, l1On, l1, l2On, windowMs, fence, intervalMs))
    }

    private fun tag(epc: String, ts: Long, rssi: Int = -60) = TagRecord(epc, rssi, 1, ts)

    /** Passa cada leitura sozinha, como chega do leitor, e devolve as horas que saíram. */
    private fun TagFilterEngine.feed(vararg t: TagRecord) = t.flatMap { process(listOf(it)) }.map { it.androidTs }

    @Test fun cercaSaiNaHoraEAnimalFicaNaCamada2() {
        val e = engine()
        val out = e.process(listOf(tag(boi1, 0), tag(estaca1, 0), tag(boi1, 50)))
        assertEquals(listOf(estaca1), out.map { it.epc })   // fora da lista da Camada 1 e mesmo assim entra
        assertEquals(listOf(boi1), e.flushAllNow().map { it.epc })
    }

    @Test fun noMaximoUmaPorSegundoPorEpc() {
        val e = engine()
        assertEquals(listOf(0L, 1000L, 2100L, 3100L),
            e.feed(tag(estaca1, 0), tag(estaca1, 200), tag(estaca1, 999), tag(estaca1, 1000),
                tag(estaca1, 1500), tag(estaca1, 2100), tag(estaca1, 3099), tag(estaca1, 3100)))
    }

    @Test fun epcsDiferentesNaoSeAtrapalham() {
        val out = engine().process(listOf(tag(estaca1, 0), tag(estaca2, 10), tag(estaca1, 20), tag(estaca2, 30)))
        assertEquals(listOf(estaca1 to 0L, estaca2 to 10L), out.map { it.epc to it.androidTs })
    }

    @Test fun mesmaHoraNoMesmoLoteSaiUmaSo() {
        assertEquals(1, engine().process(listOf(tag(estaca1, 500), tag(estaca1, 500), tag(estaca1, 500))).size)
    }

    @Test fun intervaloZeroSaiTudo() {
        assertEquals(5, engine(intervalMs = 0).feed(*Array(5) { tag(estaca1, 100L) }).size)
    }

    @Test fun relogioVoltandoNaoTravaACerca() {
        assertEquals(listOf(5_000L, 1_000L, 2_000L),
            engine().feed(tag(estaca1, 5_000), tag(estaca1, 1_000), tag(estaca1, 1_500), tag(estaca1, 2_000)))
    }

    @Test fun listaDeCercaVaziaFicaIgualAntes() {
        val e = engine(fence = "  ")
        assertTrue(e.process(listOf(tag(estaca1, 0), tag(boi1, 0))).isEmpty())  // estaca1 cai na Camada 1, boi1 vai pra Camada 2
        assertEquals(listOf(boi1), e.flushAllNow().map { it.epc })
    }

    @Test fun filtroDesligadoNaoMexeEmNada() {
        val t = List(4) { tag(estaca1, 0) } + tag(boi1, 0)
        assertEquals(t, engine(filterOn = false).process(t))
    }

    @Test fun semCamada2CercaContinuaLimitadaEAnimalPassa() {
        val out = engine(l2On = false).process(listOf(tag(estaca1, 0), tag(estaca1, 10), tag(boi1, 0), tag(boi1, 10)))
        assertEquals(listOf(estaca1, boi1, boi1), out.map { it.epc })
    }

    @Test fun semCamada1CercaContinuaLimitada() {
        val e = engine(l1On = false)
        assertEquals(1, e.process(listOf(tag(estaca1, 0), tag(estaca1, 10))).size)
        assertTrue(e.process(listOf(tag("FFFF", 0))).isEmpty())   // não-cerca vai pra Camada 2
    }

    @Test fun contadorDaTelaSomaCercaEAnimaisNovos() {
        val e = engine()
        e.process(listOf(tag(estaca1, 0), tag(estaca1, 10), tag(estaca1, 1_000), tag(boi1, 0), tag(boi1, 5), tag(boi2, 5)))
        assertEquals(4, e.newEntriesSeen())   // 2 leituras de cerca que saíram + 2 animais novos
    }

    @Test fun startZeraOLimiteDaCerca() {
        val e = engine()
        assertEquals(1, e.feed(tag(estaca1, 0)).size)
        e.start(TagFilterEngine.Config(true, true, l1, true, 600_000L, cerca, 1_000L))
        assertEquals(1, e.feed(tag(estaca1, 10)).size)
    }

    @Test fun flushNoPararSaiEmOrdemDeHora() {
        val e = engine()
        // melhor RSSI de cada boi chega em horas fora da ordem de entrada
        e.process(listOf(tag(boi1, 100, -70), tag(boi2, 50, -70), tag(boi1, 900, -40), tag(boi2, 300, -40)))
        assertEquals(listOf(300L, 900L), e.flushAllNow().map { it.androidTs })
        // com 2 a ordem do mapa pode acertar por sorte — 50 em hora decrescente
        e.process((0 until 50).map { tag("00760000000%05d".format(it), (50 - it) * 1_000L) })
        val ts = e.flushAllNow().map { it.androidTs }
        assertEquals(50, ts.size)
        assertEquals(ts.sorted(), ts)
    }

    @Test fun sweepSaiEmOrdemDeHora() {
        val e = engine(windowMs = 1)
        val epcs = (0 until 50).map { "00760000000%05d".format(it) }
        e.process(epcs.mapIndexed { i, epc -> tag(epc, (50 - i) * 1_000L) })   // horas decrescentes
        Thread.sleep(20)
        val ts = e.sweepExpired().map { it.androidTs }
        assertEquals(50, ts.size)
        assertEquals(ts.sorted(), ts)
    }

    // Cenários de volume com 20 leituras/s de uma estaca (taxa de exemplo).

    @Test fun tratorParado10MinPertoDaEstaca() {
        val e = engine()
        val lidas = (0 until 10 * 60 * 20).map { tag(estaca1, it * 50L) }
        assertEquals(600, e.process(lidas).size)   // 12000 leituras viram 600 linhas
    }

    @Test fun passadaDe4SegundosAinda4Pontos() {
        val e = engine()
        // passando a 2 m/s, estaca à vista por ~4 s; RSSI sobe e desce
        val lidas = (0 until 80).map { i -> tag(estaca1, 10_000L + i * 50L, -75 + (40 - kotlin.math.abs(i - 40)) / 2) }
        val out = e.process(lidas)
        assertEquals(4, out.size)
        assertEquals(listOf(10_000L, 11_000L, 12_000L, 13_000L), out.map { it.androidTs })
    }
}
