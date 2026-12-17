package dev.voicebot.tv.speech

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.speech.SpeechRecognizer
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.SettingsStore

internal object VoiceDiagnostics {
    fun log(context: Context) {
        val services = RecognitionCatalog.query(context.packageManager)
        val available = SpeechRecognizer.isRecognitionAvailable(context)
        val onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val setting = SettingsStore.read(context).recognizerId.ifEmpty { "default" }
        val warm = SettingsStore.read(context).keepWarm
        Log.i(
            Logx.TAG,
            "DIAG recognitionAvailable=$available onDeviceAvailable=$onDevice " +
                "recordAudioPermission=$granted appOp=${appOpSummary(context)} setting=$setting keepWarm=$warm",
        )
        Log.i(
            Logx.TAG,
            "DIAG services=${services.joinToString { "${it.label}=${it.id}" }.ifEmpty { "none" }}",
        )
        Log.i(Logx.TAG, "DIAG foreground ${VoiceRuntime.describe()}")
    }

    fun appOpSummary(context: Context): String {
        val mode = recordAudioMode(context)
        return AppOpModes.name(mode)
    }

    private fun recordAudioMode(context: Context): Int {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return AppOpModes.DEFAULT
        val uid = Process.myUid()
        return if (Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, uid, context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, uid, context.packageName)
        }
    }
}
