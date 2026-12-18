package com.uhflogger.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class ImuHeadingTest {

    /** Veículo simulado: giro a 50 Hz (com erro [bias]), fix GNSS a cada 0,5 s. */
    private class Sim(val imu: ImuHeading = ImuHeading(), var heading: Double, val bias: Double = 0.0) {
        var t = 1000.0; var x = 0.0; var y = 0.0
        fun run(seconds: Double, speed: Double, turnDegS: Double = 0.0, reverse: Boolean = false,
                fast: Boolean = speed > 1.2, gnssJump: Double = 0.0) {
            val steps = (seconds / 0.02).toInt()
            for (i in 1..steps) {
                t += 0.02
                heading += turnDegS * 0.02
                imu.onYawRate(turnDegS + bias, t)
                val dir = Math.toRadians(if (reverse) heading + 180 else heading)
                x += speed * 0.02 * sin(dir); y += speed * 0.02 * cos(dir)
                if (i % 25 == 0) {
                    val lat = -20.0 + Math.toDegrees(y / 6_371_000.0)
                    val lon = -50.0 + Math.toDegrees(x / (6_371_000.0 * cos(Math.toRadians(-20.0))))
                    val gb = if (speed > 0) ImuHeading.norm(Math.toDegrees(dir) + gnssJump) else null
                    imu.onFix(t, lat, lon, speed, gb, fast)
                }
            }
        }
        fun err() = abs(ImuHeading.wrap(imu.heading()!! - heading))
    }

    @Test fun rapidoAncoraEDevagarEmLinhaRetaSegura() {
        val s = Sim(heading = 30.0, bias = 0.05)
        s.run(10.0, 2.0)
        assertTrue(s.err() < 1)
        s.run(300.0, 0.5)              // 5 min devagar: sem âncora derivaria 15°
        assertEquals("desloc", s.imu.source)
        assertTrue("erro ${s.err()}", s.err() < 5)
    }

    @Test fun devagarFazendoCurvaAcompanhaPeloGiro() {
        val s = Sim(heading = 0.0)
        s.run(10.0, 2.0)
        s.run(30.0, 0.5, turnDegS = 3.0)   // vira 90° devagar
        assertTrue("erro ${s.err()}", s.err() < 3)
    }

    @Test fun paradoCongelaEAprendeBias() {
        val s = Sim(heading = 90.0, bias = 0.3)
        s.run(10.0, 2.0)
        val antes = s.err()            // ~1,4°: atraso do ajuste com bias ainda não aprendido
        s.run(120.0, 0.0)              // 2 min parado: sem congelar derivaria 36°
        assertTrue(s.imu.stopped)
        assertTrue("piorou ${s.err() - antes}", s.err() - antes < 1.5)   // só os ~3,5 s até detectar parada
        assertEquals(0.3, s.imu.biasDegS, 0.02)
    }

    @Test fun reDevagarNaoInverteORumo() {
        val s = Sim(heading = 0.0)
        s.run(10.0, 2.0)
        s.run(40.0, 0.5)
        s.run(60.0, 0.5, reverse = true)
        assertTrue("erro ${s.err()}", s.err() < 5)
    }

    @Test fun ancoraDeReNaoConfirmadaECorrigidaPeloGnssRapido() {
        val s = Sim(heading = 0.0)
        s.run(40.0, 0.5, reverse = true)   // começa de ré: supõe pra frente, fica 180° errado
        assertFalse(s.imu.confirmed)
        assertTrue(s.err() > 170)
        s.run(5.0, 2.0)
        assertTrue(s.imu.confirmed)
        assertTrue("erro ${s.err()}", s.err() < 1)
    }

    @Test fun reRapidaMarcaReSemEstragarRumo() {
        val s = Sim(heading = 0.0)
        s.run(10.0, 2.0)
        s.run(5.0, 1.5, reverse = true)
        assertTrue(s.imu.reverse)
        assertTrue("erro ${s.err()}", s.err() < 1)
    }

    @Test fun saltoCurtoDoGnssEDescartadoPeloGiro() {
        val s = Sim(heading = 235.0)
        s.run(10.0, 1.6)
        s.run(2.0, 1.6, gnssJump = 70.0)   // teste a pé 15/12: GNSS pulou ~70° por ~2 s
        assertTrue(s.imu.gnssRejected)
        assertTrue("erro ${s.err()}", s.err() < 1)
        s.run(3.0, 1.6)
        assertFalse(s.imu.gnssRejected)
        assertTrue("erro ${s.err()}", s.err() < 1)
    }

    @Test fun partidaComGnssErradoNaoViraRe() {
        val s = Sim(heading = 250.0)
        s.run(2.0, 1.6, gnssJump = 130.0)  // teste de carro 16/12: 4 fixes da partida ~130° errados
        assertFalse(s.imu.confirmed)
        s.run(5.0, 1.6)                    // GNSS bom: confirmando no 1º fix isto virava "ré" por 15 s
        assertFalse(s.imu.reverse)
        assertTrue(s.imu.confirmed)
        assertTrue("erro ${s.err()}", s.err() < 1)
    }

    @Test fun discordanciaLongaReancoraNoGnss() {
        val s = Sim(heading = 0.0)
        s.run(10.0, 2.0)
        s.run(10.0, 2.0, gnssJump = 45.0)  // > GATE_HOLD_S discordando: confia no GNSS
        assertFalse(s.imu.gnssRejected)
        assertEquals(45.0, ImuHeading.wrap(s.imu.heading()!! - s.heading), 1.0)
    }
}
