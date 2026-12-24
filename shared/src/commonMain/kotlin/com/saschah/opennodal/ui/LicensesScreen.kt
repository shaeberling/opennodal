package com.saschah.opennodal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.saschah.opennodal.LICENSE_TEXTS

/** Something the app ships that others wrote. [text]: its licence's name in [LICENSE_TEXTS]. */
data class ThirdParty(val name: String, val license: String, val text: String, val note: String)

private const val APACHE = "LICENSE"

val THIRD_PARTY = listOf(
    ThirdParty("OpenCV", "Apache License 2.0", APACHE, "Image processing. opencv.org"),
    ThirdParty("Eigen", "Mozilla Public License 2.0", "MPL-2.0", "Linear algebra, unmodified. Its source: gitlab.com/libeigen/eigen, version 3.4.0"),
    ThirdParty("JSON for Modern C++", "MIT License", "nlohmann-json", "Niels Lohmann. github.com/nlohmann/json"),
    ThirdParty("libjpeg-turbo", "BSD 3-Clause and IJG License", "libjpeg-turbo", "Based in part on the work of the Independent JPEG Group."),
    ThirdParty("Carotene", "BSD 3-Clause License", "carotene", "NVIDIA. Part of OpenCV on Android."),
    ThirdParty("Berkeley SoftFloat", "BSD 3-Clause License", "SoftFloat", "Part of OpenCV."),
    ThirdParty("chi_table.h", "BSD 3-Clause License", "chi_table", "Per-Erik Forssen. Part of OpenCV."),
    ThirdParty("zlib", "zlib License", "zlib", "Part of OpenCV on iOS."),
    ThirdParty("Kotlin and kotlinx libraries", "Apache License 2.0", APACHE, "JetBrains: coroutines, serialization, datetime."),
    ThirdParty("Compose Multiplatform", "Apache License 2.0", APACHE, "JetBrains."),
    ThirdParty("AndroidX, Jetpack Compose and CameraX", "Apache License 2.0", APACHE, "The Android Open Source Project."),
    ThirdParty("Okio", "Apache License 2.0", APACHE, "Square."),
    ThirdParty("Guava, Dagger and annotations", "Apache License 2.0", APACHE, "Google, JSpecify. Used by AndroidX."),
)

@Composable
fun LicensesScreen(nav: Navigator) = Page("Licenses", nav) {
    item {
        Text(
            "OpenNodal is open source under the Apache License 2.0: github.com/shaeberling/opennodal. It is built with:",
            style = Type.bodySmall, color = on.muted, modifier = Modifier.padding(horizontal = 6.dp),
        )
    }
    items(THIRD_PARTY) { t ->
        val c = on
        Column(
            Modifier.fillMaxWidth().glass(c, RoundedCornerShape(26.dp)).pressable(true) { nav.push(Screen.LicenseText(t.name)) }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(t.name, style = Type.body, color = c.text)
            Text(t.license, style = Type.bodySmall, color = c.text)
            Text(t.note, style = Type.bodySmall, color = c.muted)
        }
    }
}

@Composable
fun LicenseTextScreen(nav: Navigator, name: String) {
    val t = remember(name) { THIRD_PARTY.first { it.name == name } }
    // By paragraph: the long ones are too much to lay out at once.
    val parts = remember(name) { paragraphs(LICENSE_TEXTS.getValue(t.text)) }
    Page(t.name, nav) {
        items(parts) { Text(it, style = Type.bodySmall, color = on.text, modifier = Modifier.padding(horizontal = 6.dp)) }
    }
}

/** [text], wrapped by hand for 80 columns, as paragraphs a phone can wrap: only lists and copyrights keep their lines. */
internal fun paragraphs(text: String): List<String> = text.split(Regex("\n\\s*\n")).map { part ->
    part.lines().map { it.trim() }.filter { l -> l.any { it != '=' && it != '-' } }
        .joinToString("\n").replace(Regex("\n(?!([-*•] |\\(?[0-9a-z]{1,2}[.)] |Copyright))"), " ")
}.filter { it.isNotBlank() }

@Composable
private fun Page(title: String, nav: Navigator, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    val c = on
    LazyColumn(
        Modifier.fillMaxSize().background(c.background).safeDrawingPadding().padding(horizontal = 16.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlassIconButton(Glyph.Back, "Back") { nav.back() }
                Spacer(Modifier.width(14.dp))
                Text(title, style = Type.title.copy(fontSize = Type.button.fontSize * 1.4f), color = c.text)
            }
        }
        content()
    }
}
