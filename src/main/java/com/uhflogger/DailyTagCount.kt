package com.uhflogger

import android.content.Context
import java.time.LocalDate
import java.time.ZoneId

/**
 * Contador "trato hoje" da tela inicial. Zera em dois casos: no clique do
 * Iniciar (reset()) e num dia novo — guarda o dia junto com o número, então
 * volta a 0 sozinho, sem alarme à meia-noite. Fechar o app não zera.
 * (O totalCount do serviço continua sendo o da sessão; este não substitui ele.)
 */
object DailyTagCount {
    private const val PREFS = "daily_tag_count"
    private const val KEY_DAY = "day"
    private const val KEY_COUNT = "count"

    @Synchronized
    fun add(context: Context, n: Int) {
        if (n <= 0) return
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = LocalDate.now().toString()
        val total = countFor(p.getString(KEY_DAY, null), p.getInt(KEY_COUNT, 0), today) + n
        p.edit().putString(KEY_DAY, today).putInt(KEY_COUNT, total).apply()
    }

    /**
     * Iniciar leitura: volta a 0. Chamar só no clique do botão, nunca em
     * startCapture() — a retomada e a reconexão automáticas passam por lá e
     * não podem zerar o número no meio do trato.
     */
    @Synchronized
    fun reset(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DAY, LocalDate.now().toString()).putInt(KEY_COUNT, 0).apply()
    }

    fun get(context: Context): Int {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return countFor(p.getString(KEY_DAY, null), p.getInt(KEY_COUNT, 0), LocalDate.now().toString())
    }

    /** Meia-noite de hoje (fuso do aparelho), em ms — para a contagem da smartbox. */
    fun startOfToday(): Long =
        LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** Número guardado só vale se for de hoje. */
    internal fun countFor(storedDay: String?, storedCount: Int, today: String): Int =
        if (storedDay == today) storedCount else 0
}
