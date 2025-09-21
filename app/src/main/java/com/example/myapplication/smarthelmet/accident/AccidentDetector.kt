package com.example.myapplication.smarthelmet.accident

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.example.myapplication.smarthelmet.PiEndpoint
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 헬멧 낙상 감지 (자이로 스파이크 + 기울기 지속)
 *
 * 순서:
 *  1) 자이로 피크 max(|gx|,|gy|,|gz|) ≥ gyroSpikeDps 가 minSpikeMs 이상 → SPIKE 확정
 *  2) SPIKE 이후 tiltWindowMs 내에 max(|roll|,|pitch|) ≥ tiltDeg 가 tiltHoldMs 이상 지속 → 사고 확정
 *  (+) 보조: SPIKE 이후 자이로가 settleGyroMax 이하로 settleHoldMs 지속되면 신뢰↑ (필수 조건은 아님)
 *
 * 폴링 대상: /imu (accel_x/y/z[g], gyro_x/y/z[dps], roll_deg, pitch_deg)
 */
class AccidentDetector(
    private val context: Context,
    // --- 임계값/시간(필요 시 InitFragment에서 튜닝) ---
    private val gyroSpikeDps: Float = 250f,   // 스파이크 임계(dps)
    private val minSpikeMs: Long = 80L,       // 스파이크 최소 지속(ms)
    private val tiltDeg: Float = 60f,         // 기울기 임계(roll/pitch deg)
    private val tiltHoldMs: Long = 500L,      // 기울기 지속 시간(ms)
    private val tiltWindowMs: Long = 3000L,   // 스파이크 후 tilt 기다리는 최대 시간(ms)
    private val settleGyroMax: Float = 20f,   // 보조: 정지/안정 자이로 상한(dps)
    private val settleHoldMs: Long = 800L,    // 보조: 정지/안정 지속(ms)
    private val refractoryMs: Long = 5000L,   // 재발신 억제(ms)
    // --- 폴링/백오프 ---
    private val pollMillis: Long = 100L,
    private val backoffStartMs: Long = 500L,
    private val backoffMaxMs: Long = 4000L,
    // --- 엔드포인트 ---
    private val fallbackBaseUrl: String? = "http://192.168.137.146:5001",
    // --- 콜백 ---
    private val onAccident: () -> Unit
) {
    companion object {
        private const val TAG = "AccidentDetectorHelmet"
        private const val PATH_IMU = "/imu"
    }

    private enum class Phase { IDLE, SPIKE, AFTER_SPIKE }

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    // 상태머신 변수
    private var phase: Phase = Phase.IDLE
    private var spikeSince: Long? = null
    private var spikeFixedAt: Long? = null
    private var tiltSince: Long? = null
    private var settleSince: Long? = null
    private var lastFiredAt: Long = -1L

    /** PiEndpoint 우선 → 실패 시 fallback 사용 */
    private fun buildUrl(path: String): String {
        runCatching { return PiEndpoint.httpUrl(context, path) }.onFailure {
            Log.w(TAG, "PiEndpoint.httpUrl 실패, fallback: ${it.message}")
        }
        val base = fallbackBaseUrl?.trimEnd('/')
        require(!(base.isNullOrEmpty())) { "PiEndpoint 실패 & fallbackBaseUrl 없음" }
        return "$base${if (path.startsWith("/")) path else "/$path"}"
    }

    /** 시작: /imu 폴링 */
    fun start() {
        if (job?.isActive == true) return
        if (scope == null) scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val urlImu = buildUrl(PATH_IMU)
        Log.i(TAG, "Start: spike≥${gyroSpikeDps}dps for ${minSpikeMs}ms → tilt≥${tiltDeg}° for ${tiltHoldMs}ms (within ${tiltWindowMs}ms)")
        resetState()

        job = scope!!.launch {
            var backoff = backoffStartMs
            while (isActive) {
                val now = SystemClock.elapsedRealtime()

                if (!isNetworkUsable()) {
                    delay(backoff); backoff = min(backoff * 2, backoffMaxMs); continue
                }

                val snap = getImuOnce(urlImu)
                if (snap == null) {
                    delay(backoff); backoff = min(backoff * 2, backoffMaxMs); continue
                } else {
                    backoff = backoffStartMs
                }

                stepStateMachine(now, snap)
                delay(pollMillis)
            }
        }
    }

    /** 중지 */
    fun stop() {
        job?.cancel()
        job = null
        Log.i(TAG, "Stopped")
    }

    // -------------------- 상태머신 --------------------
    private fun resetState() {
        phase = Phase.IDLE
        spikeSince = null
        spikeFixedAt = null
        tiltSince = null
        settleSince = null
    }

    private fun stepStateMachine(now: Long, s: ImuSnapshot) {
        val gPeak = maxAbs(s.gx, s.gy, s.gz)
        val tilt = max(abs(s.roll), abs(s.pitch))

        when (phase) {
            Phase.IDLE -> {
                if (gPeak >= gyroSpikeDps) {
                    if (spikeSince == null) spikeSince = now
                    if (now - (spikeSince ?: now) >= minSpikeMs) {
                        phase = Phase.SPIKE
                        spikeFixedAt = now
                        tiltSince = null
                        settleSince = null
                        Log.i(TAG, "SPIKE fixed: gPeak=$gPeak dps")
                    }
                } else {
                    spikeSince = null
                }
            }

            Phase.SPIKE -> {
                val sinceSpike = now - (spikeFixedAt ?: now)

                if (tilt >= tiltDeg) {
                    if (tiltSince == null) tiltSince = now
                } else tiltSince = null

                if (gPeak <= settleGyroMax) {
                    if (settleSince == null) settleSince = now
                } else settleSince = null

                val tiltOk = (tiltSince != null) && (now - (tiltSince ?: now) >= tiltHoldMs)
                val /* optional */ settleOk = (settleSince != null) && (now - (settleSince ?: now) >= settleHoldMs)

                val fire = tiltOk && (sinceSpike <= tiltWindowMs)
                if (fire) {
                    if (now - lastFiredAt >= refractoryMs) {
                        lastFiredAt = now
                        triggerAccident()
                    }
                    phase = Phase.AFTER_SPIKE
                } else if (sinceSpike > tiltWindowMs) {
                    Log.d(TAG, "SPIKE timeout without tilt")
                    resetState()
                }
            }

            Phase.AFTER_SPIKE -> {
                if (gPeak < gyroSpikeDps * 0.5f) resetState()
            }
        }
    }

    private fun triggerAccident() {
        Log.w(TAG, "ACCIDENT DETECTED")
        // detector scope에 묶어서 메인스레드 콜백
        scope?.launch(Dispatchers.Main) {
            try { onAccident() } catch (t: Throwable) { Log.e(TAG, "onAccident callback error", t) }
        }
    }

    // -------------------- 네트워크/파싱 --------------------
    private suspend fun getImuOnce(url: String): ImuSnapshot? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url).get().header("Accept", "application/json").build()
            http.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) { Log.w(TAG, "GET $url code=${res.code} body=$body"); return@withContext null }
                val j = runCatching { JSONObject(body) }.getOrElse {
                    Log.w(TAG, "JSON parse fail: ${it.message} body=$body"); return@withContext null
                }
                val ax = j.optNumberCompat("accel_x")?.toFloat() ?: 0f
                val ay = j.optNumberCompat("accel_y")?.toFloat() ?: 0f
                val az = j.optNumberCompat("accel_z")?.toFloat() ?: 1f
                val gx = j.optNumberCompat("gyro_x")?.toFloat() ?: 0f
                val gy = j.optNumberCompat("gyro_y")?.toFloat() ?: 0f
                val gz = j.optNumberCompat("gyro_z")?.toFloat() ?: 0f
                val roll = j.optNumberCompat("roll_deg")?.toFloat() ?: 0f
                val pitch = j.optNumberCompat("pitch_deg")?.toFloat() ?: 0f
                ImuSnapshot(ax, ay, az, gx, gy, gz, roll, pitch)
            }
        } catch (e: IOException) {
            Log.e(TAG, "getImuOnce IO fail $url", e); null
        } catch (t: Throwable) {
            Log.e(TAG, "getImuOnce exception $url", t); null
        }
    }

    private fun isNetworkUsable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun maxAbs(vararg v: Float): Float {
        var m = 0f
        for (x in v) m = max(m, abs(x))
        return m
    }

    data class ImuSnapshot(
        val ax: Float, val ay: Float, val az: Float, // g
        val gx: Float, val gy: Float, val gz: Float, // dps
        val roll: Float, val pitch: Float            // deg
    )

    private fun JSONObject.optNumberCompat(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        return when (val raw = opt(key)) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        }
    }
}
