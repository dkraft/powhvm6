package com.dkraft.powhvm6

import org.json.JSONArray
import org.json.JSONObject

/** One phase of the plan shown in the confirm dialog: the writes it makes and when it ends. */
data class CalPlanPhase(val phase: String, val label: String, val writes: List<String>, val until: String)

/** Everything a calibration run would do, from GET /api/v1/calibration/status (when idle). */
data class CalPlan(
    val phases: List<CalPlanPhase>,
    val restore: List<String>,
    val chargectl: String,
    val aborts: List<String>,
    val abortAction: String,
    val never: String
)

data class CalRunInfo(
    val phase: String,
    val phaseLabel: String,
    val elapsedS: Double,
    val phaseElapsedS: Double?,
    val status: String,
    val reason: String?,
    val restTopV: Double?,
    val restBottomV: Double?,
    val capacityAh: Double?,
    val writes: Int,
    val restoreFailed: List<String>,
    val dv10Mv: Double?
)

data class CalLastRun(
    val status: String,
    val reason: String?,
    val endedMs: Long?,
    val capacityAh: Double?,
    val restTopV: Double?,
    val restBottomV: Double?
)

data class CalStatus(
    val state: String,                 // idle | running | restoring
    val active: Boolean,
    val starting: Boolean,
    val message: String?,
    val v: Double?,
    val chargeA: Double?,
    val dischargeA: Double?,
    val run: CalRunInfo?,
    val lastRun: CalLastRun?,
    val canStart: Boolean,
    val problems: List<String>,
    val plan: CalPlan?,
    val token: String?
)

/** Coulomb-counted state of charge from /api/v1/now (Pi script v1.18+). */
data class SocCounted(
    val pct: Double?,
    val remainingAh: Double?,
    val capacityAh: Double,
    val calibrated: Boolean,
    val synced: Boolean
)

/** Compact calibration state carried in /api/v1/now. */
data class CalBrief(val active: Boolean, val phaseLabel: String?, val elapsedS: Double?)

class CalibrationUnsupported(msg: String) : Exception(msg)

object CalibrationApi {
    private fun optD(o: JSONObject, k: String): Double? =
        if (!o.has(k) || o.isNull(k)) null else o.optDouble(k).takeIf { !it.isNaN() }

    private fun optS(o: JSONObject, k: String): String? =
        if (!o.has(k) || o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() }

    private fun strings(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val x = a.opt(i)
            when (x) {
                is JSONObject -> x.optString("text").takeIf { it.isNotEmpty() }
                is String -> x
                else -> null
            }
        }
    }

    fun parseSoc(o: JSONObject?): SocCounted? {
        o ?: return null
        return SocCounted(
            pct = optD(o, "pct"),
            remainingAh = optD(o, "remaining_ah"),
            capacityAh = o.optDouble("capacity_ah", 200.0),
            calibrated = o.optBoolean("calibrated", false),
            synced = o.optBoolean("synced", false)
        )
    }

    fun parseBrief(o: JSONObject?): CalBrief? {
        o ?: return null
        return CalBrief(o.optBoolean("active", false), optS(o, "phase_label"), optD(o, "elapsed_s"))
    }

    fun parseStatus(o: JSONObject): CalStatus {
        val live = o.optJSONObject("live")
        val r = o.optJSONObject("run")
        val run = r?.let {
            val phases = it.optJSONArray("phases")
            val lastPh = if (phases != null && phases.length() > 0) phases.optJSONObject(phases.length() - 1) else null
            CalRunInfo(
                phase = it.optString("phase"),
                phaseLabel = it.optString("phase_label", it.optString("phase")),
                elapsedS = it.optDouble("elapsed_s", 0.0),
                phaseElapsedS = optD(it, "phase_elapsed_s"),
                status = it.optString("status"),
                reason = optS(it, "reason"),
                restTopV = optD(it, "rest_top_v"),
                restBottomV = optD(it, "rest_bottom_v"),
                capacityAh = optD(it, "capacity_ah"),
                writes = it.optInt("writes"),
                restoreFailed = it.optJSONArray("restore_failed")?.let { a -> (0 until a.length()).map { i -> a.optString(i) } } ?: emptyList(),
                dv10Mv = lastPh?.let { p -> optD(p, "dv_10min_mv") }
            )
        }
        val lr = o.optJSONObject("last_run")?.let {
            CalLastRun(
                status = it.optString("status"),
                reason = optS(it, "reason"),
                endedMs = optD(it, "ended")?.let { e -> (e * 1000).toLong() },
                capacityAh = optD(it, "capacity_ah"),
                restTopV = optD(it, "rest_top_v"),
                restBottomV = optD(it, "rest_bottom_v")
            )
        }
        val p = o.optJSONObject("plan")
        val plan = p?.let {
            val phases = mutableListOf<CalPlanPhase>()
            it.optJSONArray("phases")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { ph ->
                    phases += CalPlanPhase(ph.optString("phase"), ph.optString("label"), strings(ph.optJSONArray("writes")), ph.optString("until"))
                }
            }
            CalPlan(phases, strings(it.optJSONArray("restore")), it.optString("chargectl"),
                strings(it.optJSONArray("aborts")), it.optString("abort_action"), it.optString("never"))
        }
        return CalStatus(
            state = o.optString("state", "idle"),
            active = o.optBoolean("active", false),
            starting = o.optBoolean("starting", false),
            message = optS(o, "message"),
            v = live?.let { optD(it, "v") },
            chargeA = live?.let { optD(it, "charge_a") },
            dischargeA = live?.let { optD(it, "discharge_a") },
            run = run,
            lastRun = lr,
            canStart = o.optBoolean("can_start", false),
            problems = o.optJSONArray("problems")?.let { a -> (0 until a.length()).map { i -> a.optString(i) } } ?: emptyList(),
            plan = plan,
            token = optS(o, "confirm_token")
        )
    }

    private fun request(host: String, method: String, path: String, body: JSONObject? = null): Pair<Int, JSONObject?> {
        val conn = java.net.URL("http://$host$path").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 10000
        conn.requestMethod = method
        if (method == "POST") {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write((body ?: JSONObject()).toString().toByteArray()) }
        }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream)
            .bufferedReader().use { it.readText() }
        if (code == 404) throw CalibrationUnsupported("This Pi script has no calibration yet. Update hdmi-inverter.py on the Pi.")
        return code to runCatching { JSONObject(text) }.getOrNull()
    }

    fun status(host: String): CalStatus {
        val (code, o) = request(host, "GET", "/api/v1/calibration/status")
        if (code !in 200..299 || o == null) throw Exception(o?.optString("message") ?: "HTTP $code")
        return parseStatus(o)
    }

    /** Starts a run. [token] comes from the status shown in the confirm dialog. */
    fun start(host: String, token: String): String {
        val body = JSONObject().put("confirm", token).put("accept", "START CALIBRATION")
        val (code, o) = request(host, "POST", "/api/v1/calibration/start", body)
        val m = o?.optString("message")?.takeIf { it.isNotEmpty() } ?: "HTTP $code"
        if (code !in 200..299) throw Exception(m)
        return m
    }

    fun cancel(host: String): String {
        val (code, o) = request(host, "POST", "/api/v1/calibration/cancel", JSONObject())
        val m = o?.optString("message")?.takeIf { it.isNotEmpty() } ?: "HTTP $code"
        if (code !in 200..299) throw Exception(m)
        return m
    }
}

/** Live-group tile: counted SoC, shown next to Load power. "uncalibrated" until a calibration has measured capacity. */
fun socField(s: SocCounted?): Field? {
    s ?: return null
    val text = s.pct?.let { "${Math.round(it)} %" } ?: "—"
    val sub = when {
        !s.synced -> "waiting for a full charge"
        !s.calibrated -> "uncalibrated · 200 Ah nom."
        else -> "of ${Math.round(s.capacityAh)} Ah measured"
    }
    return Field("soc_counted", "SoC (counted)", "live", text, s.pct, sub = sub)
}
