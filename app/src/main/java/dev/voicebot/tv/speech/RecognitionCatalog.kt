package dev.voicebot.tv.speech

import android.content.ComponentName
import android.content.pm.PackageManager
import android.speech.RecognitionService

internal data class RecognizerServiceInfo(
    val id: String,
    val label: String,
)

internal object RecognitionCatalog {
    fun query(packageManager: PackageManager): List<RecognizerServiceInfo> {
        val intent = android.content.Intent(RecognitionService.SERVICE_INTERFACE)
        return packageManager.queryIntentServices(intent, PackageManager.GET_META_DATA)
            .mapNotNull { resolve ->
                val service = resolve.serviceInfo ?: return@mapNotNull null
                val component = ComponentName(service.packageName, service.name)
                val label = resolve.loadLabel(packageManager)?.toString()?.trim().orEmpty()
                    .ifBlank { service.packageName }
                RecognizerServiceInfo(id = component.flattenToString(), label = label)
            }
            .distinctBy { it.id }
    }
}
