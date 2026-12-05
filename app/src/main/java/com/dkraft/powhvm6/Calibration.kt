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
    val never: String,
    val configLines: List<String> = emptyList(),
    val writeCount: Int? = null,
    val maxWrites: Int? = null
)

/** How one end of the pack was found (v1.20): the first BMS cutting out ("bms_cutoff"), the 4 A tail, or the floor. */
data class CalEnd(
    val endBy: String?,
    val trigger: String?,
    val cutV: Double?,
    val text: String?,
    val settledV: Double?,
    val nudgeWh: Double?,
    val nudgeNote: String?,
    val restedV: Double?
)

/** After the small draw at the top: did the BMS reconnect? */
data class CalReconnect(val checked: Boolean, val steady: Boolean?, val vRange5min: Double?, val drawSmooth: Boolean?, val text: String)

/** Calibration config on the Pi (GET/POST /api/v1/calibration/config). Saving it is not an inverter write. */
data class CalConfigSpec(val key: String, val label: String, val unit: String, val min: Double?, val max: Double?,
                         val step: Double?, val options: List<Double>?, val default: Double)

data class CalConfig(
    val values: Map<String, Double>,
    val spec: List<CalConfigSpec>,
    val derived: Map<String, Double>,
    val locked: Boolean,
    val note: String?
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
    val dv10Mv: Double?,
    val top: CalEnd? = null,
    val bottom: CalEnd? = null,
    val reconnect: CalReconnect? = null,
    val nudgeWhSoFar: Double? = null
)

data class CalLastRun(
    val status: String,
    val reason: String?,
    val endedMs: Long?,
    val capacityAh: Double?,
    val restTopV: Double?,
    val restBottomV: Double?,
    val top: CalEnd? = null,
    val bottom: CalEnd? = null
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
    val token: String?,
    val awaitingConfirm: Boolean = false,
    val continueToken: String? = null,
    val prompt: String? = null,
    val nudgeWh: Double? = null,
    val peakV: Double? = null,
    val cutoffV: Double? = null,
    val derivedToGrid: Int? = null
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
data class CalBrief(val active: Boolean, val phaseLabel: String?, val elapsedS: Double?, val awaitingConfirm: Boolean = false)

/** Phase names the Pi uses -> labels (also used by graph 2 when the status labels aren't loaded). */
val CAL_PHASE_LABELS = mapOf(
    "charge" to "Charging to top", "rest_top" to "Settling at top", "nudge_top" to "Small draw after top",
    "await_confirm" to "Waiting for you: check battery volts", "measure_top" to "Measuring rested top",
    "discharge" to "Discharging", "nudge_bottom" to "Small charge after bottom",
    "rest_bottom" to "Resting at bottom", "recharge" to "Recharging", "restoring" to "Restoring settings"
)

fun calPhaseLabel(name: String): String = CAL_PHASE_LABELS[name] ?: name.replace('_', ' ')

/** "BMS cutoff at 56.8 V" / "4 A tail at 56.9 V" / "floor at 48.0 V". */
fun calEndText(endBy: String?, cutV: Double?): String? {
    endBy ?: return null
    val v = cutV?.let { String.format(java.util.Locale.US, " at %.1f V", it) } ?: ""
    return when (endBy) {
        "bms_cutoff" -> "BMS cutoff$v"
        "tail" -> "4 A tail$v"
        "floor" -> "floor$v"
        else -> endBy.replace('_', ' ') + v
    }
}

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
        return CalBrief(o.optBoolean("active", false), optS(o, "phase_label"), optD(o, "elapsed_s"),
            o.optBoolean("awaiting_confirm", false))
    }

    private fun parseEnd(o: JSONObject?): CalEnd? {
        o ?: return null
        return CalEnd(optS(o, "end_by"), optS(o, "trigger"), optD(o, "cut_v"), optS(o, "text"), optD(o, "settled_v"),
            optD(o, "nudge_wh"), optS(o, "nudge_note"), optD(o, "rested_v"))
    }

    fun parseConfig(o: JSONObject): CalConfig {
        val vals = mutableMapOf<String, Double>()
        o.optJSONObject("config")?.let { c -> c.keys().forEach { k -> vals[k] = c.optDouble(k) } }
        val spec = mutableListOf<CalConfigSpec>()
        o.optJSONObject("spec")?.let { sp ->
            sp.keys().forEach { k ->
                val x = sp.optJSONObject(k) ?: return@forEach
                val opts = x.optJSONArray("options")?.let { a -> (0 until a.length()).map { i -> a.optDouble(i) } }
                spec += CalConfigSpec(k, x.optString("label", k), x.optString("unit"), optD(x, "min"), optD(x, "max"),
                    optD(x, "step"), opts, x.optDouble("default"))
            }
        }
        val der = mutableMapOf<String, Double>()
        o.optJSONObject("derived")?.let { d -> d.keys().forEach { k -> der[k] = d.optDouble(k) } }
        return CalConfig(vals, spec, der, o.optBoolean("locked", false), optS(o, "note"))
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
                dv10Mv = lastPh?.let { p -> optD(p, "dv_10min_mv") },
                top = parseEnd(it.optJSONObject("top")),
                bottom = parseEnd(it.optJSONObject("bottom")),
                reconnect = it.optJSONObject("reconnect")?.let { rc ->
                    CalReconnect(rc.optBoolean("checked", false),
                        if (rc.isNull("steady") || !rc.has("steady")) null else rc.optBoolean("steady"),
                        optD(rc, "v_range_5min"),
                        if (rc.isNull("draw_smooth") || !rc.has("draw_smooth")) null else rc.optBoolean("draw_smooth"),
                        rc.optString("text"))
                },
                nudgeWhSoFar = optD(it, "nudge_wh_so_far")
            )
        }
        val lr = o.optJSONObject("last_run")?.let {
            CalLastRun(
                status = it.optString("status"),
                reason = optS(it, "reason"),
                endedMs = optD(it, "ended")?.let { e -> (e * 1000).toLong() },
                capacityAh = optD(it, "capacity_ah"),
                restTopV = optD(it, "rest_top_v"),
                restBottomV = optD(it, "rest_bottom_v"),
                top = parseEnd(it.optJSONObject("top")),
                bottom = parseEnd(it.optJSONObject("bottom"))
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
                strings(it.optJSONArray("aborts")), it.optString("abort_action"), it.optString("never"),
                strings(it.optJSONArray("config_lines")),
                if (it.has("write_count")) it.optInt("write_count") else null,
                if (it.has("max_writes")) it.optInt("max_writes") else null)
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
            token = optS(o, "confirm_token"),
            awaitingConfirm = o.optBoolean("awaiting_confirm", false),
            continueToken = optS(o, "continue_token"),
            prompt = optS(o, "prompt"),
            nudgeWh = o.optJSONObject("config")?.let { c -> optD(c, "nudge_wh") },
            peakV = o.optJSONObject("config")?.let { c -> optD(c, "peak_v") },
            cutoffV = o.optJSONObject("config")?.let { c -> optD(c, "cutoff_v") },
            derivedToGrid = o.optJSONObject("derived")?.let { d -> if (d.has("to_grid_v")) d.optInt("to_grid_v") else null }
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

    /** At the pause after the top: [action] "discharge" (Continue) or "rest_again". [token] from the status the dialog showed. */
    fun continueRun(host: String, token: String, action: String): String {
        val body = JSONObject().put("confirm", token).put("accept", "CONTINUE CALIBRATION").put("action", action)
        val (code, o) = request(host, "POST", "/api/v1/calibration/continue", body)
        val m = o?.optString("message")?.takeIf { it.isNotEmpty() } ?: "HTTP $code"
        if (code !in 200..299) throw Exception(m)
        return m
    }

    fun config(host: String): CalConfig {
        val (code, o) = request(host, "GET", "/api/v1/calibration/config")
        if (code !in 200..299 || o == null) throw Exception(o?.optString("message") ?: "HTTP $code")
        return parseConfig(o)
    }

    /** Saves the config on the Pi (validated there). Not an inverter write. */
    fun saveConfig(host: String, values: Map<String, Double>): CalConfig {
        val body = JSONObject()
        values.forEach { (k, v) -> if (v == Math.floor(v)) body.put(k, v.toLong()) else body.put(k, v) }
        val (code, o) = request(host, "POST", "/api/v1/calibration/config", body)
        if (code !in 200..299 || o == null) throw Exception(o?.optString("message")?.takeIf { it.isNotEmpty() } ?: "HTTP $code")
        return parseConfig(o)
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
