package com.saschah.opennodal.settings

import com.saschah.opennodal.platform.LensId
import com.saschah.opennodal.session.SessionJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okio.FileSystem
import okio.Path

/** The outcome of checking the camera's field of view against its pictures. */
@Serializable
data class LensCheck(
    val key: String,
    val build: String,
    /** Factor on the reported focal length; 1 when the camera had it right. */
    val scale: Double,
    /** Horizontal field of view the camera reported, degrees. */
    @SerialName("reported_deg") val reportedDeg: Double,
) {
    /** A correction only holds until the next system update, which may bring the phone's own. */
    fun fits(lens: LensId) = key == lens.key && (scale == 1.0 || build == lens.build)
}

@Serializable
data class Settings(
    /** Let AE run per shot (clamped by the camera) instead of locking it at the horizon. */
    @SerialName("adaptive_exposure") val adaptiveExposure: Boolean = false,
    /** Full-resolution output width: 8192 or 16384. */
    @SerialName("output_width") val outputWidth: Int = 8192,
    /** null = automatic (on for emulators and simulators). */
    @SerialName("simulated_camera") val simulatedCamera: Boolean? = null,
    val overlap: Double = 0.3,
    @SerialName("zenith_shots") val zenithShots: Int = 1,
    @SerialName("nadir_shots") val nadirShots: Int = 1,
    @SerialName("onboarding_seen") val onboardingSeen: Boolean = false,
    /** The full stitch takes more care with parallax (os_stitch_options.high_quality); slower. */
    @SerialName("high_quality") val highQuality: Boolean = false,
    /** The gallery shows spheres as little planets instead of flat panoramas. */
    @SerialName("gallery_planets") val galleryPlanets: Boolean = false,
    /** null = not checked yet: the next capture starts with it. */
    @SerialName("lens_check") val lensCheck: LensCheck? = null,
)

/** Settings in a small JSON file beside the sessions. */
class SettingsStore(private val file: Path, private val fs: FileSystem = FileSystem.SYSTEM) {
    private val state = MutableStateFlow(load())
    val settings: StateFlow<Settings> = state

    private fun load(): Settings = try {
        if (fs.exists(file)) SessionJson.decodeFromString(Settings.serializer(), fs.read(file) { readUtf8() }) else Settings()
    } catch (e: Exception) {
        Settings()
    }

    fun update(transform: (Settings) -> Settings) {
        val next = transform(state.value)
        state.value = next
        try {
            file.parent?.let { fs.createDirectories(it) }
            fs.write(file) { writeUtf8(SessionJson.encodeToString(Settings.serializer(), next)) }
        } catch (e: Exception) {
            // Settings are a convenience; a failed write keeps the in-memory value.
        }
    }
}
