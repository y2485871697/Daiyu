package app.daiyu.android.appearance

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import app.daiyu.android.MainActivity
import app.daiyu.android.attachments.OpenAttachmentActivity
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import app.daiyu.android.domain.appearance.DaiyuIconManifest
import app.daiyu.android.domain.appearance.IconComponentSnapshot
import app.daiyu.android.domain.appearance.IconComponentState
import app.daiyu.android.domain.appearance.PairedIconComponentPort

@Suppress("DEPRECATION")
class PackageManagerIconAdapter(context: Context) : PairedIconComponentPort {
    private val contextForResources = context.applicationContext
    private val packageName = context.packageName
    private val pm = context.packageManager
    override val aliasNamespace = "app.daiyu.android"
    private val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
    private fun share(action: String) = Intent(action).addCategory(Intent.CATEGORY_DEFAULT)
        .setType("*/*").setPackage(packageName)
    private val send = share(Intent.ACTION_SEND)
    private val sendMultiple = share(Intent.ACTION_SEND_MULTIPLE)

    // Cache only immutable manifest facts. MATCH_DISABLED_COMPONENTS includes old, explicitly
    // disabled defaults as well as new aliases which have never been selected.
    private val manifestEnabled by lazy {
        val result = hashMapOf<String, Boolean>()
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS
        val icons = DaiyuIconCatalog.entries.associateWith { DaiyuIconResources.drawableId(contextForResources, it) }
        fun validateFamily(intent: Intent, target: String, nameOf: (DaiyuIconCatalog.Entry) -> String) {
            val activity = pm.getActivityInfo(ComponentName(packageName, target), 0)
            check(activity.enabled && activity.applicationInfo.enabled && activity.targetActivity == null) {
                "Disabled or invalid alias target: $target"
            }
            val matches = pm.queryIntentActivities(intent, flags).associateBy { it.activityInfo.name }
            check(matches.size == icons.size) { "Unexpected alias count for ${intent.action}" }
            for ((entry, icon) in icons) {
                val name = nameOf(entry)
                val info = matches.getValue(name).activityInfo
                check(info.packageName == packageName && info.targetActivity == target && info.exported) {
                    "Invalid exported activity-alias: $name"
                }
                check(icon != 0 && info.icon == icon) { "Missing or mismatched icon: $name" }
                result[name] = info.enabled
            }
        }
        validateFamily(launcher, MainActivity::class.java.name) { it.componentName(aliasNamespace) }
        validateFamily(send, OpenAttachmentActivity::class.java.name) { DaiyuIconManifest.shareComponentName(aliasNamespace, it) }
        val multiple = pm.queryIntentActivities(sendMultiple, flags).mapTo(hashSetOf()) { it.activityInfo.name }
        check(multiple == icons.keys.mapTo(hashSetOf()) { DaiyuIconManifest.shareComponentName(aliasNamespace, it) }) {
            "SEND_MULTIPLE aliases differ from SEND"
        }
        result
    }

    override fun validate(componentName: String) {
        require(componentName in manifestEnabled) { "Not an owned icon alias: $componentName" }
    }

    private fun component(name: String): ComponentName {
        validate(name)
        return ComponentName(packageName, name)
    }

    override fun validatedEnabledAliases(): Set<String> {
        // Resolve live entries in two package-scoped queries instead of 128 per-component IPCs.
        // SEND_MULTIPLE uses the very same components as SEND, validated once above.
        val aliases = manifestEnabled
        val active = linkedSetOf<String>()
        for (intent in listOf(launcher, send)) {
            for (match in pm.queryIntentActivities(intent, 0)) {
                val name = match.activityInfo.name
                check(name in aliases) { "Unexpected active alias: $name" }
                active += name
            }
        }
        return active
    }

    override fun snapshot(componentName: String): IconComponentSnapshot {
        val component = component(componentName)
        val explicit = fromPm(pm.getComponentEnabledSetting(component))
        val declared = manifestEnabled.getValue(componentName)
        val enabled = contextForResources.applicationInfo.enabled && when (explicit) {
            IconComponentState.ENABLED -> true
            IconComponentState.DEFAULT -> declared
            else -> false
        }
        return IconComponentSnapshot(explicit, enabled)
    }

    override fun setState(componentName: String, state: IconComponentState) {
        pm.setComponentEnabledSetting(component(componentName), when (state) {
            IconComponentState.DEFAULT -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            IconComponentState.ENABLED -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            IconComponentState.DISABLED -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            IconComponentState.DISABLED_USER -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
            IconComponentState.DISABLED_UNTIL_USED -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        }, PackageManager.DONT_KILL_APP)
    }

    private fun fromPm(state: Int): IconComponentState = when (state) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> IconComponentState.DEFAULT
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> IconComponentState.ENABLED
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> IconComponentState.DISABLED
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> IconComponentState.DISABLED_USER
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> IconComponentState.DISABLED_UNTIL_USED
        else -> error("Unknown component state $state")
    }
}
