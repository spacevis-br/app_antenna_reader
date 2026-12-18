package com.uhflogger.service

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Rumo do veículo por IMU (giroscópio) ancorada no GNSS — sem magnetômetro.
 *
 * Rumo = yaw integrado do giroscópio + `off` (ajuste). O ajuste é corrigido
 * sempre que existe uma referência boa:
 *  - rápido (histerese GNSS do serviço): bearing Doppler do GNSS, a cada fix;
 *  - devagar andando: direção do deslocamento depois de [BASE_M] m em linha
 *    reta (o próprio giro confirma que não virou) — mesmo esquema "fix-to-fix"
 *    do AgOpenGPS;
 *  - parado: trator não gira parado → congela o yaw e aprende o erro (bias)
 *    do giroscópio.
 * Ré: referência ~180° contra o giro = ré. Devagar corrige o ajuste com +180;
 * rápido só marca [reverse] (por [REVERSE_HOLD_S] s no máximo, depois confia
 * no GNSS e reancora — evita inverter uma passada boa depois de deriva longa).
 * Salto do GNSS rápido: bearing que discorda do giro > [GATE_DEG] é descartado
 * ([gnssRejected], vale o giro) por até [GATE_HOLD_S] s; se continuar
 * discordando, quem derivou foi o giro → reancora no GNSS.
 *
 * A primeira âncora vinda do deslocamento supõe "pra frente" e fica não
 * confirmada: na 1ª passada rápida o GNSS manda sem checar ré (a "trava de
 * ré" que o AgOpenGPS teve, PR #249 do AgOpenWeb).
 *
 * O GNSS rápido só confirma a âncora depois de [CONFIRM_FIXES] fixes seguidos
 * concordando (< [GATE_DEG]) — teste de carro 16/12: os primeiros bearings da
 * partida vieram ~120° errados e, confirmando no 1º fix, o carro indo pra frente
 * virou "ré" por 15 s. Até confirmar, segue o GNSS sem checar ré nem salto.
 *
 * Kotlin puro, sem Android, pra rodar em teste JVM. Não é thread-safe: o
 * serviço chama tudo da mesma thread de sensores/localização.
 * Tempos em segundos do MESMO relógio (elapsedRealtime) pra giro e fixes.
 */
class ImuHeading {
    /** Yaw integrado do giro, referência arbitrária (graus, sem módulo). */
    var yaw = 0.0; private set
    /** Erro estimado do giroscópio (°/s), aprendido parado. */
    var biasDegS = 0.0; private set
    /** Giro integrado bruto (sem bias, sem congelar parado) — só pra análise offline. */
    var gyroRaw = 0.0; private set
    /** null = ainda sem âncora (quem usa cai pro magnetômetro). */
    var offset: Double? = null; private set
    /** Âncora já confirmada pelo GNSS rápido (só então a checagem de ré rápida vale). */
    var confirmed = false; private set
    /** Última referência rápida pareceu ré. */
    var reverse = false; private set
    /** Último bearing GNSS rápido descartado: discordou do giro > [GATE_DEG] (salto do GNSS). */
    var gnssRejected = false; private set
    /** Parado agora (GNSS < [STOP_SPEED] há >= [STOP_MIN_S] s). */
    var stopped = false; private set
    /** "gnss", "desloc" ou "" — de onde veio a última correção. */
    var source = ""; private set
    var lastAnchorT = Double.NaN; private set

    private var lastGyroT = Double.NaN
    private var lastFixT = Double.NaN
    private var stoppedSince = Double.NaN
    private var reverseHeld = 0.0
    private var disagreeSince = Double.NaN
    private var agreeing = 0   // fixes rápidos seguidos concordando, pra confirmar a âncora
    private var lat0 = Double.NaN
    private var cosLat0 = 1.0
    private class P(val t: Double, val x: Double, val y: Double, val yaw: Double)
    private val buf = ArrayDeque<P>()

    fun reset() {
        yaw = 0.0; biasDegS = 0.0; gyroRaw = 0.0; offset = null; confirmed = false; reverse = false
        stopped = false; source = ""; lastAnchorT = Double.NaN; lastGyroT = Double.NaN
        lastFixT = Double.NaN; stoppedSince = Double.NaN; reverseHeld = 0.0; lat0 = Double.NaN
        gnssRejected = false; disagreeSince = Double.NaN; agreeing = 0
        buf.clear()
    }

    /** Rumo do corpo do veículo (0..360), ou null sem âncora. */
    fun heading(): Double? = offset?.let { norm(yaw + it) }

    /** Giro em torno da vertical, no sentido do bearing (horário visto de cima = +). */
    fun onYawRate(rateDegS: Double, t: Double) {
        val dt = t - lastGyroT
        lastGyroT = t
        if (dt.isNaN() || dt <= 0 || dt > MAX_GYRO_GAP_S) return   // buraco de sensor: não inventa giro
        gyroRaw += rateDegS * dt
        // Sem fix recente não dá pra afirmar que está parado.
        val parado = stopped && t - lastFixT < STOP_MIN_S
        val r = rateDegS - biasDegS
        if (parado && abs(r) < STOP_MAX_RATE) biasDegS += (rateDegS - biasDegS) * dt / BIAS_TAU_S
        else yaw += r * dt
    }

    /**
     * Fix GNSS (só GPS_PROVIDER). [fast] = histerese de bearing GNSS do serviço;
     * [gnssBearing] = bearing Doppler do fix (null se não tem).
     */
    fun onFix(t: Double, lat: Double, lon: Double, speed: Double, gnssBearing: Double?, fast: Boolean) {
        val dtFix = if (lastFixT.isNaN()) 0.0 else (t - lastFixT).coerceIn(0.0, 5.0)
        lastFixT = t
        if (speed < STOP_SPEED) { if (stoppedSince.isNaN()) stoppedSince = t } else stoppedSince = Double.NaN
        stopped = !stoppedSince.isNaN() && t - stoppedSince >= STOP_MIN_S

        if (fast && gnssBearing != null) {
            buf.clear()
            val d = wrap(gnssBearing - yaw)
            val off = offset
            if (off == null || !confirmed) {
                agreeing = if (off != null && abs(wrap(d - off)) > GATE_DEG) 1 else agreeing + 1
                offset = d
            } else {
                val e = abs(wrap(d - off))
                val holding = reverseHeld < REVERSE_HOLD_S
                if (e > REVERSE_DEG && holding) {                 // ré rápida: não aprende
                    reverse = true; gnssRejected = false; disagreeSince = Double.NaN
                    reverseHeld += dtFix; return
                }
                if (e > GATE_DEG && holding && (disagreeSince.isNaN() || t - disagreeSince < GATE_HOLD_S)) {
                    // GNSS pulou e o giro não virou (multipath, telhado de zinco): vale o giro, não aprende.
                    if (disagreeSince.isNaN()) disagreeSince = t
                    reverse = false; gnssRejected = true; return
                }
                // Discordou por tempo demais (giro derivou, ou ré longa): reancora no GNSS.
                offset = if (e > GATE_DEG) d else off + wrap(d - off) * GAIN_FAST
            }
            if (agreeing >= CONFIRM_FIXES) confirmed = true
            reverse = false; reverseHeld = 0.0
            disagreeSince = Double.NaN; gnssRejected = false
            source = "gnss"; lastAnchorT = t
            return
        }
        reverse = false; reverseHeld = 0.0; disagreeSince = Double.NaN; gnssRejected = false
        if (speed < MIN_MOVE_SPEED) return

        if (lat0.isNaN()) { lat0 = lat; cosLat0 = cos(Math.toRadians(lat)) }
        val x = Math.toRadians(lon) * EARTH_R * cosLat0
        val y = Math.toRadians(lat - lat0) * EARTH_R
        buf.addLast(P(t, x, y, yaw))
        while (buf.isNotEmpty() && t - buf.first().t > BUF_MAX_S) buf.removeFirst()

        // Ponto mais recente que já está a >= BASE_M (base mais curta possível).
        val n = buf.last()
        var j = buf.size - 2
        while (j >= 0 && hypot(n.x - buf[j].x, n.y - buf[j].y) < BASE_M) j--
        if (j < 0) return
        for (k in j until buf.size) if (abs(buf[k].yaw - n.yaw) >= STRAIGHT_DEG) return  // virou no meio
        val hd = Math.toDegrees(atan2(n.x - buf[j].x, n.y - buf[j].y))
        repeat(j + 1) { buf.removeFirst() }

        val off = offset
        if (off == null) {
            offset = wrap(hd - yaw); confirmed = false          // supõe pra frente
        } else {
            val e = wrap(hd - (yaw + off))
            when {
                abs(e) < FORWARD_DEG -> offset = off + e * GAIN_SLOW
                abs(e) > REVERSE_DEG -> offset = off + wrap(e - 180) * GAIN_SLOW   // ré devagar
                else -> return                                    // incoerente (pulo de GPS): ignora
            }
        }
        source = "desloc"; lastAnchorT = t
    }

    companion object {
        // Calibráveis em campo — valores validados na simulação (testes a pé e de carro, 12/2026).
        const val BASE_M = 10.0            // deslocamento mínimo pra virar referência
        const val STRAIGHT_DEG = 8.0       // giro máximo dentro da base pra contar como reto
        const val BUF_MAX_S = 60.0
        const val MIN_MOVE_SPEED = 0.15    // abaixo disso o chip segura a posição
        const val GAIN_FAST = 0.1
        const val GAIN_SLOW = 0.3
        const val FORWARD_DEG = 60.0
        const val REVERSE_DEG = 120.0
        const val REVERSE_HOLD_S = 15.0
        // Filtro de salto do GNSS (teste a pé 15/12: pulo de ~2 s pra 306° num rumo de 235°).
        // HOLD precisa ser maior que o pulo: com 2 s reancorava no valor errado.
        const val GATE_DEG = 30.0
        const val GATE_HOLD_S = 5.0
        // 3 não bastou no teste de carro 16/12: o erro da partida se repetiu por 3-4 fixes.
        const val CONFIRM_FIXES = 5
        const val STOP_SPEED = 0.1
        const val STOP_MIN_S = 3.0
        const val STOP_MAX_RATE = 1.0      // °/s: acima disso está girando, não está parado
        const val BIAS_TAU_S = 20.0
        const val MAX_GYRO_GAP_S = 0.5
        private const val EARTH_R = 6_371_000.0

        fun wrap(a: Double): Double { val m = ((a % 360) + 540) % 360; return m - 180 }
        fun norm(a: Double): Double = ((a % 360) + 360) % 360
    }
}
