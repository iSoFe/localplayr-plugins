package com.example.plugin.clipper

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import com.example.plugins.LocalPlayerPlugin
import com.example.plugins.PluginHost
import com.example.plugins.PluginPlayerButton
import com.example.plugins.PluginPlayerOverlay
import com.example.plugins.PluginSetting
import com.example.plugins.PluginTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Clipper: a scissors button in the player opens a clip editor over the player with a timeline and two
 * draggable handles. Clips are kept in the "Clips" section, can be replayed, or saved as a video file.
 */
class ClipperPlugin : LocalPlayerPlugin() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onLoad(host: PluginHost) {
        val store = ClipStore(File(host.dataDir, "clips.json"))
        val playback = ClipPlayback(host, scope)

        host.declareSettings(
            listOf(
                PluginSetting.Header(tr("Marking", "التحديد")),
                PluginSetting.Slider(
                    key = "defaultLength",
                    title = tr("Default clip length", "الطول الافتراضي للمقطع"),
                    summary = tr("How long the clip is when you open the editor.", "طول المقطع عند فتح المحرر."),
                    default = 30f, min = 5f, max = 120f, step = 5f, unit = tr(" s", " ث")
                ),
                PluginSetting.Slider(
                    key = "marginBefore",
                    title = tr("Margin before the start", "هامش قبل البداية"),
                    summary = tr("Adds a little extra before the point you mark.", "يضيف جزءًا صغيرًا قبل النقطة التي تحدّدها."),
                    default = 0f, min = 0f, max = 10f, step = 1f, unit = tr(" s", " ث")
                ),
                PluginSetting.Slider(
                    key = "marginAfter",
                    title = tr("Margin after the end", "هامش بعد النهاية"),
                    summary = tr("Adds a little extra after the point you mark.", "يضيف جزءًا صغيرًا بعد النقطة التي تحدّدها."),
                    default = 0f, min = 0f, max = 10f, step = 1f, unit = tr(" s", " ث")
                ),
                PluginSetting.Header(tr("Saving as a video", "الحفظ كفيديو")),
                PluginSetting.Text(
                    key = "exportFolder",
                    title = tr("Folder name", "اسم المجلد"),
                    summary = tr("Clips are saved in Movies/<this name>.", "تُحفظ المقاطع في Movies/<هذا الاسم>."),
                    default = "Clipper",
                    hint = "Clipper"
                )
            )
        )

        host.registerPlayerOverlay(PluginPlayerOverlay(id = "editor") { ClipEditor(host, store, scope) })
        host.registerPlayerButton(
            PluginPlayerButton(
                id = "clip",
                title = tr("Clip", "قص مقطع"),
                icon = Icons.Filled.ContentCut
            ) { host.showOverlay("editor") }
        )

        host.registerTab(
            PluginTab(id = "clips", title = tr("Clips", "المقاطع"), icon = Icons.Filled.ContentCut) {
                ClipsScreen(host, store, playback, scope)
            }
        )
        host.log("Clipper loaded")
    }
}
