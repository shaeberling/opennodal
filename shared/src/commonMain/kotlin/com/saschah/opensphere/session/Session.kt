package com.saschah.opensphere.session

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * session.json, exactly as docs/SESSION-FORMAT.md describes it. Optional fields
 * are nullable and left out when null, so the core sees "absent" rather than 0.
 */

@Serializable
data class SessionDevice(
    val platform: String,
    val make: String? = null,
    val model: String? = null,
    val simulated: Boolean = false,
)

@Serializable
data class SessionCamera(
    @SerialName("image_width") val imageWidth: Int,
    @SerialName("image_height") val imageHeight: Int,
    @SerialName("focal_px") val focalPx: Double,
    val cx: Double? = null,
    val cy: Double? = null,
    @SerialName("intrinsics_source") val intrinsicsSource: String? = null,
    @SerialName("focal_mm") val focalMm: Double? = null,
    @SerialName("focal_35mm") val focal35mm: Double? = null,
    /** Android SENSOR_INFO_TIMESTAMP_SOURCE ("realtime" / "unknown"), iOS "host". Informative. */
    @SerialName("timestamp_source") val timestampSource: String? = null,
)

@Serializable
data class SessionPlan(
    @SerialName("hfov_deg") val hfovDeg: Double,
    @SerialName("vfov_deg") val vfovDeg: Double,
    val overlap: Double,
    @SerialName("zenith_shots") val zenithShots: Int,
    @SerialName("nadir_shots") val nadirShots: Int,
    /** Which planner made the targets; sessions from before it was recorded used version 1. */
    val version: Int = 1,
)

@Serializable
data class SessionLocation(val lat: Double, val lon: Double, val alt: Double? = null)

@Serializable
data class SessionFrame(
    val file: String,
    val target: Int? = null,
    @SerialName("t_ns") val tNs: Long? = null,
    /** world_from_device [w, x, y, z] at the exposure midpoint. */
    val q: List<Double>,
    @SerialName("exposure_s") val exposureS: Double? = null,
    val iso: Double? = null,
    val captured: String? = null,
)

@Serializable
data class GroundTruth(val q: List<List<Double>>)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Session(
    @EncodeDefault val version: Int = 1,
    val id: String,
    val created: String? = null,
    val device: SessionDevice,
    @SerialName("app_version") val appVersion: String? = null,
    val camera: SessionCamera,
    val plan: SessionPlan? = null,
    @SerialName("exposure_lock") val exposureLock: Boolean? = null,
    @SerialName("north_heading_of_y_deg") val northHeadingOfYDeg: Double? = null,
    val location: SessionLocation? = null,
    val frames: List<SessionFrame> = emptyList(),
    @SerialName("ground_truth") val groundTruth: GroundTruth? = null,
) {
    fun toJson(): String = SessionJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(text: String): Session = SessionJson.decodeFromString(serializer(), text)
    }
}

val SessionJson = Json {
    prettyPrint = true
    explicitNulls = false
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** The parts of report.json the app reads. */
@Serializable
data class StitchReport(
    val ok: Boolean = false,
    val error: String? = null,
    /** What stitched it, e.g. "OpenSphere 0.1.3 (da2b32b)". */
    val software: String? = null,
    /** Stitched with os_stitch_options.high_quality. */
    @SerialName("high_quality") val highQuality: Boolean = false,
    val output: ReportOutput? = null,
    val intrinsics: ReportIntrinsics? = null,
    val frames: List<ReportFrame> = emptyList(),
    val pairs: Int? = null,
    @SerialName("timings_ms") val timingsMs: Map<String, Double> = emptyMap(),
) {
    companion object {
        fun parse(json: String): StitchReport? = try {
            SessionJson.decodeFromString(serializer(), json)
        } catch (e: Exception) {
            null
        }
    }
}

@Serializable
data class ReportOutput(
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("cropped_top") val croppedTop: Int? = null,
    @SerialName("cropped_height") val croppedHeight: Int? = null,
)

@Serializable
data class ReportIntrinsics(
    @SerialName("focal_px") val focalPx: Double? = null,
    val k1: Double? = null,
    val k2: Double? = null,
)

@Serializable
data class ReportFrame(
    val index: Int,
    val matches: Int? = null,
    @SerialName("rms_deg") val rmsDeg: Double? = null,
    val flagged: Boolean = false,
    val reason: String? = null,
)
