package app.flip.patches.voice

import app.flip.patches.voice.Constants.COMPATIBILITY_GOOGLE_VOICE
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.intOption
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml

private const val EMERGENCY_PKG = "app.flip.emergency"

/**
 * Keeps MicroG RE (app.revanced.android.gms) and its Cloud Messaging service alive on devices with
 * aggressive OEM battery/RAM management (such as Xiaomi HyperOS) using Shizuku.
 */
@Suppress("unused")
val microGKeepAlivePatch = patch(
    name = "MicroG keep-alive",
    description = "Uses Shizuku (when running and authorized) to apply OS-level Doze/background/standby " +
        "exemptions, disable aggressive cached-app / HyperOS Greezer freezing, and periodically nudge " +
        "MicroG RE Cloud Messaging so incoming Google Voice call notifications stay reliable.",
) {
    compatibleWith(COMPATIBILITY_GOOGLE_VOICE)

    dependsOn(gmsCoreSupportPatch, shizukuSupportPatch)

    val heartbeatIntervalMinutesOption = intOption(
        key = "heartbeatIntervalMinutes",
        default = 3,
        title = "Heartbeat interval (minutes)",
        description = "How often (in minutes, 1-60) to check and nudge MicroG RE Cloud Messaging via Shizuku.",
        required = false,
    ) { it == null || it in 1..60 }

    val applyFreezerTweaksOption = booleanOption(
        key = "applyFreezerTweaks",
        default = true,
        title = "Disable cached app freezer / HyperOS Greezer",
        description = "Uses Shizuku to disable Android's cached_apps_freezer and Xiaomi HyperOS background " +
            "freezer/sleep-network throttling so MicroG's push socket stays alive across screen-off.",
        required = false,
    )

    execute {
        val intervalMinutes = (heartbeatIntervalMinutesOption.value ?: 3).coerceIn(1, 60)
        val applyFreezerTweaks = applyFreezerTweaksOption.value ?: true

        resourceXml("AndroidManifest.xml").use { manifest ->
            val root = manifest.root
            val application = manifest.elements("application").first()
            val packageName = root.attribute("package")!!

            val existingPerms = manifest.elements("uses-permission")
                .mapNotNull { it.attribute("android:name") }
                .toSet()
            if ("android.permission.RECEIVE_BOOT_COMPLETED" !in existingPerms) {
                root.insertChild(application.index, "uses-permission") {
                    setAttribute("android:name", "android.permission.RECEIVE_BOOT_COMPLETED")
                }
            }

            application.appendChild("meta-data") {
                setAttribute("android:name", "app.flip.keepalive.ENABLED")
                setAttribute("android:value", "true")
            }
            application.appendChild("meta-data") {
                setAttribute("android:name", "app.flip.keepalive.GMS_PACKAGE")
                setAttribute("android:value", GMS_PACKAGE)
            }
            application.appendChild("meta-data") {
                setAttribute("android:name", "app.flip.keepalive.INTERVAL_MINUTES")
                setAttribute("android:value", intervalMinutes.toString())
            }
            application.appendChild("meta-data") {
                setAttribute("android:name", "app.flip.keepalive.FREEZER_TWEAKS")
                setAttribute("android:value", applyFreezerTweaks.toString())
            }

            application.appendChild("provider") {
                setAttribute("android:name", "$EMERGENCY_PKG.MicroGKeepAlive")
                setAttribute("android:authorities", "$packageName.keepalive")
                setAttribute("android:exported", "false")
            }

            application.appendChild("receiver") {
                setAttribute("android:name", "$EMERGENCY_PKG.MicroGKeepAliveReceiver")
                setAttribute("android:exported", "false")
                appendChild("intent-filter") {
                    appendChild("action") {
                        setAttribute("android:name", "android.intent.action.BOOT_COMPLETED")
                    }
                    appendChild("action") {
                        setAttribute("android:name", "android.intent.action.MY_PACKAGE_REPLACED")
                    }
                }
            }
        }
    }
}
