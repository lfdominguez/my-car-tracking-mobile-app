package com.domivega.gps_car.network

import com.domivega.gps_car.data.ConnectionFailReason

import android.util.Log
import com.domivega.gps_car.data.FuelLogEntry
import com.domivega.gps_car.data.TicketReadOutcome
import com.domivega.gps_car.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class ApiClient(private val settings: AppSettings) {
    private val json = Json {
        ignoreUnknownKeys = true
        // Do not include fields that are null in JSON (so optional car fields are omitted when unavailable)
        explicitNulls = false
        encodeDefaults = true
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    /** The token the next request will carry; callers bind a refusal to it. */
    val currentToken: String
        get() = settings.apiToken

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    suspend fun postJson(url: String, body: String): Result<String> {
        // Use withContext(Dispatchers.IO) to ensure the synchronous network call
        // runs on a background I/O thread, avoiding NetworkOnMainThreadException.
        return withContext(Dispatchers.IO) {
            runCatching {
                val requestBody = body.toRequestBody(JSON_MEDIA_TYPE)

                val request = Request.Builder()
                    .url(url)
                    .post(requestBody)
                    // Use a standard HTTP Content-Type header explicitly for clarity
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Authorization", "Basic ${settings.apiToken}")
                    .build()

                Log.d("ApiClient", "Sending POST to $url. Body size: ${requestBody.contentLength()} bytes")

                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        // Include the response body in the error for better debugging
                        val errorBody = resp.body.string()
                        error("HTTP ${resp.code}: $errorBody")
                    }
                    // Check for null body before calling string()
                    resp.body.string()
                }
            }
        }
    }

    suspend fun startSession(startedAtMs: Long = System.currentTimeMillis()): Result<StartResponse> {
        val tank = settings.tankCapacityL.takeIf { it > 0.0 }
        val startRequest = StartRequest(
            timestampStart = rfc3339FromEpochMillis(startedAtMs),
            tankCapacityL = tank,
        )

        Log.d("ApiClient", "Starting session at $startedAtMs (${startRequest.timestampStart})")

        val body = json.encodeToString(StartRequest.serializer(), startRequest)
        val r = postJson(settings.startUrl, body)
        return r.map { responseBody ->
            StartResponse(id = resolveTrackingId(responseBody, startedAtMs))
        }
    }

    suspend fun getUrl(url: String, authorized: Boolean = false): Result<String> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(url).get()
                if (authorized) {
                    builder.addHeader("Authorization", "Basic ${settings.apiToken}")
                }
                client.newCall(builder.build()).execute().use { resp ->
                    val responseBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code}: $responseBody")
                    }
                    responseBody
                }
            }
        }
    }

    /** GET returning the HTTP status and body instead of failing on non-2xx. */
    private suspend fun getReply(url: String, authorized: Boolean): Result<HttpReply> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(url).get()
                if (authorized) {
                    builder.addHeader("Authorization", "Basic ${settings.apiToken}")
                }
                client.newCall(builder.build()).execute().use { resp ->
                    HttpReply(code = resp.code, body = resp.body.string())
                }
            }
        }
    }

    /**
     * Health check on the API origin, then `GET /api/track/ping` with the device token.
     *
     * Read-only on purpose: the old start/stop smoke left a tiny finished trip on the
     * server every time. Never calls start/stop.
     */
    suspend fun testConnection(): ConnectionTestResult {
        val healthUrl = healthUrlFromTrackUrl(settings.startUrl)
            ?: return ConnectionTestResult.Failed("Start URL is missing or invalid", ConnectionFailReason.StartUrlInvalid)

        val health = getUrl(healthUrl, authorized = false)
        if (health.isFailure) {
            return ConnectionTestResult.Unreachable(
                health.exceptionOrNull()?.message ?: "health failed",
            )
        }

        if (settings.apiToken.isBlank()) {
            return ConnectionTestResult.Failed("API token is empty", ConnectionFailReason.TokenEmpty)
        }

        val pingUrl = TrackPing.resolveUrl(settings.pingUrl, settings.startUrl)
            ?: return ConnectionTestResult.Failed("Ping URL is missing or invalid", ConnectionFailReason.PingUrlInvalid)

        return getReply(pingUrl, authorized = true).fold(
            onSuccess = { reply -> TrackPing.classify(reply.code, reply.body) },
            onFailure = { e -> ConnectionTestResult.Unreachable(e.message ?: "ping failed") },
        )
    }

    suspend fun stopSession(id: String): Result<Unit> {
        val body = json.encodeToString(StopRequest.serializer(), StopRequest(id))
        return postJson(settings.stopUrl, body).map { }
    }

    /**
     * Sends a receipt photo for reading. Server-side OCR can take a minute when
     * another photo is queued, so this call waits far longer than the others.
     */
    suspend fun readFuelTicket(photoJpeg: ByteArray, country: String?): TicketReadOutcome {
        val base = trackEndpointFromTrackUrl(settings.startUrl, FuelLogApi.TICKET_PATH)
            ?.toHttpUrlOrNull()
            ?: return TicketReadOutcome.Failed("Start URL is missing or invalid")
        // Where the receipt was issued: settles a bare "$" and the date order.
        val url = base.newBuilder()
            .apply { if (country != null) addQueryParameter("country", country) }
            .build()
        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(url)
                    .post(photoJpeg.toRequestBody("image/jpeg".toMediaType()))
                    .addHeader("Authorization", "Basic ${settings.apiToken}")
                    .build()
                val slow = client.newBuilder()
                    .writeTimeout(60, TimeUnit.SECONDS)
                    .readTimeout(150, TimeUnit.SECONDS)
                    .build()
                slow.newCall(request).execute().use { resp ->
                    FuelLogApi.classifyTicket(resp.code, resp.body.string())
                }
            }.getOrElse { TicketReadOutcome.Failed(it.message ?: "network error") }
        }
    }

    suspend fun saveFuelLog(entry: FuelLogEntry): Result<Unit> {
        val url = trackEndpointFromTrackUrl(settings.startUrl, FuelLogApi.LOG_PATH)
            ?: return Result.failure(IllegalStateException("Start URL is missing or invalid"))
        val body = runCatching {
            json.encodeToString(FuelLogRequest.serializer(), FuelLogApi.request(entry))
        }.getOrElse { return Result.failure(it) }
        return postJson(url, body).map { }
    }

    suspend fun sendSamples(samples: List<Sample>): Result<SampleBatchResponse> {
        val request = SampleBatchRequest(samples)
        val body = json.encodeToString(SampleBatchRequest.serializer(), request)
        return postJson(settings.samplesUrl, body).map {
            json.decodeFromString(SampleBatchResponse.serializer(), it)
        }
    }
}

internal data class HttpReply(val code: Int, val body: String)

sealed class ConnectionTestResult {
    /** Token accepted. */
    data class Ok(val carName: String?) : ConnectionTestResult()
    data class Unreachable(val detail: String) : ConnectionTestResult()
    data class Unauthorized(val detail: String) : ConnectionTestResult()
    /** Server reachable but too old for `/api/track/ping` (404): token not checked. */
    data class TokenNotVerified(val detail: String) : ConnectionTestResult()
    data class Failed(
        val detail: String,
        val reason: ConnectionFailReason = ConnectionFailReason.Other,
    ) : ConnectionTestResult()
}

@Serializable
data class StartRequest(
    /** RFC3339 / ISO-8601 instant string (Rust DateTime). */
    @SerialName("timestamp_start")
    val timestampStart: String,
    /** Optional tank capacity (L) for fuel-level trip cross-check; omit when unknown. */
    @SerialName("tank_capacity_l")
    val tankCapacityL: Double? = null,
)


@Serializable
data class StartResponse(
    @SerialName("id") val id: String
)

@Serializable
data class StopRequest(
    val id: String
)

@Serializable
data class SampleBatchRequest(
    val samples: List<Sample>
)

@Serializable
data class SampleBatchResponse(
    val accepted: Int,
    val rejected: List<RejectedSample>
)

@Serializable
data class RejectedSample(
    @SerialName("recorded_at")
    val recordedAt: Long,
    val reason: String
)

@Serializable
data class Sample(
    @SerialName("tracking_id")
    val trackingId: String,

    @SerialName("recorded_at")
    val recordedAt: Long = System.currentTimeMillis(),

    /**
     * GPS is optional. Samples are produced by a fixed 1 Hz clock and carry
     * coordinates only when a fresh, accurate fix is available, so engine telemetry
     * survives tunnels, garages and cold starts. `explicitNulls = false` drops these
     * three fields from the payload entirely when null; the platform stores such a
     * point with no geography.
     */
    val lat: Double? = null,
    val lon: Double? = null,
    val acc: Double? = null,

    // Fuel & Engine Performance
    // Null means "not read", never 0: the queue stores samples with explicitNulls = false,
    // so a non-null default would turn a missed PID into RPM 0 / speed 0 on decode, which
    // the platform reads as engine off (hybrid) or EV-mode driving.
    @SerialName("vehicle_engine_rpm")
    val vehicleEngineRpm: Double? = null,
    @SerialName("vehicle_speed_kph")
    val vehicleSpeedKph: Double? = null,
    @SerialName("fuel_consumption_rate")
    val fuelConsumptionRate: Double? = null,
    @SerialName("engine_load_pct")
    val engineLoadPct: Double? = null,
    @SerialName("absolute_engine_load_pct")
    val absoluteEngineLoadPct: Double? = null,
    @SerialName("short_term_fuel_trim_pct")
    val shortTermFuelTrimPct: Double? = null,
    @SerialName("long_term_fuel_trim_pct")
    val longTermFuelTrimPct: Double? = null,
    @SerialName("fuel_level_pct")
    val fuelLevelPct: Double? = null,

    // Driving Style & Safety
    @SerialName("accelerator_pedal_pct")
    val acceleratorPedalPct: Double? = null,
    @SerialName("ambient_air_temp_c")
    val ambientAirTempC: Double? = null,

    // Vehicle Health & Context
    @SerialName("odometer_value_km")
    val odometerValueKm: Double? = null,
    @SerialName("engine_coolant_temp_c")
    val engineCoolantTempC: Double? = null,
    @SerialName("manifold_absolute_pressure_kpa")
    val manifoldAbsolutePressureKpa: Double? = null,
    @SerialName("control_module_voltage")
    val controlModuleVoltage: Double? = null,
    @SerialName("engine_on_time")
    val engineOnTime: Double? = null,
    @SerialName(value="mass_air_flow")
    val massAirFlow: Double? = null,
    @SerialName(value="lambda_cmd")
    val lambdaCmd: Double? = null,
    /** OBD PID 33 barometric pressure (kPa). */
    @SerialName("atmospheric_pressure")
    val atmosphericPressure: Double? = null,
    /** OBD PID 0F intake air temperature (°C). */
    @SerialName("intake_air_temperature")
    val intakeAirTemperature: Double? = null,
    @SerialName("battery_soc_pct")
    val batterySocPct: Double? = null,
    @SerialName("battery_power_kw")
    val batteryPowerKw: Double? = null,
    /** HV pack voltage (V) from PID 0x9A, as on the dashboard's HV line. */
    @SerialName("hv_battery_voltage_v")
    val hvBatteryVoltageV: Double? = null,
    /** HV pack current (A) from PID 0x9A; positive = discharge, negative = charging. */
    @SerialName("hv_battery_current_a")
    val hvBatteryCurrentA: Double? = null,
    /** OBD PID 0x31: distance since diagnostic codes were cleared (km), not the odometer. */
    @SerialName("distance_since_dtc_clear_km")
    val distanceSinceDtcClearKm: Double? = null,

    /**
     * Phone motion aggregated over this sample's second. Horizontal magnitudes are in
     * the world frame with gravity removed, so they do not depend on how the phone is
     * oriented. The backend uses them to size harsh accel/brake events that the OBD
     * speed series can only detect at 1 km/h resolution.
     */
    @SerialName("accel_peak_mps2")
    val accelPeakMps2: Double? = null,
    @SerialName("accel_rms_mps2")
    val accelRmsMps2: Double? = null,
    /** Largest tilt swing during the second; the backend rejects handled-phone windows. */
    @SerialName("device_tilt_delta_deg")
    val deviceTiltDeltaDeg: Double? = null,

    /**
     * Fault codes read once at trip start (opt-in), carried by one sample only.
     * Absent = not read; `[]` = read, no codes. Mode 03 stored / Mode 07 pending.
     */
    @SerialName("dtc_codes")
    val dtcCodes: List<String>? = null,
    @SerialName("pending_dtc_codes")
    val pendingDtcCodes: List<String>? = null,
)
