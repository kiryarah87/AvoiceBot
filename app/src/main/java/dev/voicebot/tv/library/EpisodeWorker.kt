package dev.voicebot.tv.library

import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.VoiceBotApp
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.overlay.ChatOverlayService
import java.util.concurrent.TimeUnit

/** Daily series check. The warm service also runs one if the last check is older than 20 hours. */
class EpisodeWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val user = applicationContext.getSystemService(UserManager::class.java)
        if (user != null && !user.isUserUnlocked) return Result.retry()
        val app = applicationContext as? VoiceBotApp ?: return Result.failure()
        return try {
            app.ensureStarted()
            if (!app.isLibraryReady()) return Result.retry()
            if (!SettingsStore.read(applicationContext).notifyEpisodes) return Result.success()
            EpisodeSync.check(applicationContext, app.library)
            val intent = Intent(applicationContext, ChatOverlayService::class.java).setAction(Actions.EPISODES)
            applicationContext.startForegroundService(intent)
            Result.success()
        } catch (error: Exception) {
            Log.i(Logx.TAG, "Episode check will retry: ${error.javaClass.simpleName}")
            Result.retry()
        }
    }

    companion object {
        private const val NAME = "voicebot-new-episodes"

        fun ensure(context: Context) {
            val request = PeriodicWorkRequest.Builder(EpisodeWorker::class.java, 24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
