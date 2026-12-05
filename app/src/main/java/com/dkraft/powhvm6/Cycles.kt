package com.dkraft.powhvm6

import org.json.JSONObject

/** One calibration phase: charge, rest_top, nudge_top, await_confirm, measure_top, discharge, nudge_bottom, rest_bottom, recharge (v1.20). */
data class CyclePhase(val name: String, val startMs: Long?, val endMs: Long?, val restedV: Double?)

/** Summary of a stored battery cycle (GET /api/v1/cycles/last). */
data class CycleSummary(
    val id: Long,
    val type: String,
    val active: Boolean,
    val startMs: Long,
    val endMs: Long?,
    val durationS: Double,
    val trigger: String?,
    val endReason: String?,
    val vStart: Double?,
    val vEnd: Double?,
    val vMin: Double?,
    val vMax: Double?,
    val whOut: Double,
    val whIn: Double,
    val ahOut: Double,
    val ahIn: Double,
    val avgOutW: Double,
    val peakOutW: Double,
    val gridLost: Boolean,
    val phases: List<CyclePhase> = emptyList(),
    val restTopV: Double? = null,
    val restBottomV: Double? = null,
    val capacityAh: Double? = null,
    val capacityWh: Double? = null,
    val status: String? = null,
    val topEnd: String? = null,
    val topCutV: Double? = null,
    val topSettledV: Double? = null,
    val bottomEnd: String? = null,
    val bottomCutV: Double? = null,
    val nudgeTopWh: Double? = null,
    val nudgeBottomWh: Double? = null
)

/** One point of a cycle's minute series (averaged when the Pi downsamples). */
data class CyclePoint(
    val tMs: Long,
    val v: Double?,
    val inW: Double?,
    val outW: Double?,
    val loadW: Double?,
    val pvW: Double?,
    val soc: Double?,
    val phase: String?
)

/** Reply of /cycles/last: [cycle] is null when nothing of that type has been recorded yet. */
data class CycleLast(val type: String, val cycle: CycleSummary?, val series: List<CyclePoint>)

class CyclesUnsupported(msg: String) : Exception(msg)

object CyclesApi {
    private fun optD(o: JSONObject, k: String): Double? =
        if (!o.has(k) || o.isNull(k)) null else o.optDouble(k).takeIf { !it.isNaN() }

    private fun optS(o: JSONObject, k: String): String? =
        if (!o.has(k) || o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() }

    private fun epochMs(o: JSONObject, k: String): Long? = optD(o, k)?.let { (it * 1000.0).toLong() }

    fun parseLast(o: JSONObject): CycleLast {
        val type = o.optString("type", "consumption")
        val c = o.optJSONObject("cycle")
        val summary = c?.let {
            val phases = mutableListOf<CyclePhase>()
            it.optJSONArray("phases")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { p ->
                    phases += CyclePhase(
                        name = p.optString("name"),
                        startMs = epochMs(p, "start"),
                        endMs = epochMs(p, "end"),
                        restedV = optD(p, "rested_v")
                    )
                }
            }
            CycleSummary(
                id = it.optLong("id"),
                type = it.optString("type", type),
                active = it.optBoolean("active", false),
                startMs = epochMs(it, "start_epoch") ?: 0L,
                endMs = epochMs(it, "end_epoch"),
                durationS = it.optDouble("duration_s", 0.0),
                trigger = optS(it, "trigger"),
                endReason = optS(it, "end_reason"),
                vStart = optD(it, "v_start"),
                vEnd = optD(it, "v_end"),
                vMin = optD(it, "v_min"),
                vMax = optD(it, "v_max"),
                whOut = it.optDouble("wh_out", 0.0),
                whIn = it.optDouble("wh_in", 0.0),
                ahOut = it.optDouble("ah_out", 0.0),
                ahIn = it.optDouble("ah_in", 0.0),
                avgOutW = it.optDouble("avg_out_w", 0.0),
                peakOutW = it.optDouble("peak_out_w", 0.0),
                gridLost = it.optBoolean("grid_lost", false),
                phases = phases,
                restTopV = optD(it, "rest_top_v"),
                restBottomV = optD(it, "rest_bottom_v"),
                capacityAh = optD(it, "capacity_ah"),
                capacityWh = optD(it, "capacity_wh"),
                status = optS(it, "status"),
                topEnd = optS(it, "top_end"),
                topCutV = optD(it, "top_cut_v"),
                topSettledV = optD(it, "top_settled_v"),
                bottomEnd = optS(it, "bottom_end"),
                bottomCutV = optD(it, "bottom_cut_v"),
                nudgeTopWh = optD(it, "nudge_top_wh"),
                nudgeBottomWh = optD(it, "nudge_bottom_wh")
            )
        }
        val series = mutableListOf<CyclePoint>()
        o.optJSONArray("series")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { p ->
                series += CyclePoint(
                    tMs = (p.optLong("t") * 1000L),
                    v = optD(p, "v"),
                    inW = optD(p, "in_w"),
                    outW = optD(p, "out_w"),
                    loadW = optD(p, "load_w"),
                    pvW = optD(p, "pv_w"),
                    soc = optD(p, "soc"),
                    phase = optS(p, "phase")
                )
            }
        }
        return CycleLast(type, summary, series)
    }

    fun last(host: String, type: String, points: Int = 300): CycleLast {
        val conn = java.net.URL("http://$host/api/v1/cycles/last?type=$type&points=$points")
            .openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 8000
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream)
            .bufferedReader().use { it.readText() }
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (code == 404)
            throw CyclesUnsupported("This Pi script doesn't record battery cycles yet. Update hdmi-inverter.py on the Pi.")
        if (code !in 200..299) throw Exception(o?.optString("message")?.takeIf { it.isNotEmpty() } ?: "HTTP $code")
        return parseLast(o ?: throw Exception("Bad reply from the Pi"))
    }
}
