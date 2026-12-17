package dev.voicebot.tv.data

import android.content.Context
import dev.voicebot.tv.transport.HttpConfig

data class AppSettings(
    val transport: String,
    val httpBaseUrl: String,
    val httpToken: String,
    val recognizerId: String = "",
    val keepWarm: Boolean = true,
    val appAliases: String = "",
    val rememberHistory: Boolean = true,
    val notifyEpisodes: Boolean = true,
    val sleepFade: Boolean = true,
    val standbyKeycode: Int = 223,
) {
    fun toHttpConfig(): HttpConfig {
        return HttpConfig(
            baseUrl = httpBaseUrl.trim(),
            bearerToken = httpToken.trim(),
        )
    }
}

object TransportMode {
    const val DEBUG = "debug"
    const val HTTP = "http"
}

object SettingsStore {
    private const val PREFS = "voicebot_settings"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_URL = "http_base_url"
    private const val KEY_TOKEN = "http_token"
    private const val KEY_RECOGNIZER = "recognizer_id"
    private const val KEY_KEEP_WARM = "keep_warm"
    private const val KEY_ALIASES = "app_aliases"
    private const val KEY_HISTORY = "remember_history"
    private const val KEY_EPISODES = "notify_episodes"
    private const val KEY_FADE = "sleep_fade"
    private const val KEY_STANDBY = "standby_keycode"
    private const val KEY_VOLUME_STEPS = "sleep_volume_steps"
    private const val KEY_EPISODE_CHECK = "episode_check_at"
    private const val KEY_HOUSEKEEPING = "housekeeping_at"

    fun read(context: Context): AppSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val transport = prefs.getString(KEY_TRANSPORT, TransportMode.DEBUG) ?: TransportMode.DEBUG
        return AppSettings(
            transport = if (transport == TransportMode.HTTP) TransportMode.HTTP else TransportMode.DEBUG,
            httpBaseUrl = prefs.getString(KEY_URL, "") ?: "",
            httpToken = prefs.getString(KEY_TOKEN, "") ?: "",
            recognizerId = prefs.getString(KEY_RECOGNIZER, "") ?: "",
            keepWarm = prefs.getBoolean(KEY_KEEP_WARM, true),
            appAliases = prefs.getString(KEY_ALIASES, "") ?: "",
            rememberHistory = prefs.getBoolean(KEY_HISTORY, true),
            notifyEpisodes = prefs.getBoolean(KEY_EPISODES, true),
            sleepFade = prefs.getBoolean(KEY_FADE, true),
            standbyKeycode = if (prefs.getInt(KEY_STANDBY, 223) == 26) 26 else 223,
        )
    }

    fun volumeSteps(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_VOLUME_STEPS, 0)
    }

    fun setVolumeSteps(context: Context, steps: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_VOLUME_STEPS, steps.coerceAtLeast(0))
            .apply()
    }

    fun episodeCheckAt(context: Context): Long {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_EPISODE_CHECK, 0L)
    }

    fun setEpisodeCheckAt(context: Context, at: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_EPISODE_CHECK, at)
            .apply()
    }

    fun housekeepingAt(context: Context): Long {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_HOUSEKEEPING, 0L)
    }

    fun setHousekeepingAt(context: Context, at: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_HOUSEKEEPING, at)
            .commit()
    }

    fun write(context: Context, settings: AppSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRANSPORT, settings.transport)
            .putString(KEY_URL, settings.httpBaseUrl.trim())
            .putString(KEY_TOKEN, settings.httpToken.trim())
            .putString(KEY_RECOGNIZER, settings.recognizerId.trim())
            .putBoolean(KEY_KEEP_WARM, settings.keepWarm)
            .putString(KEY_ALIASES, settings.appAliases.trim())
            .putBoolean(KEY_HISTORY, settings.rememberHistory)
            .putBoolean(KEY_EPISODES, settings.notifyEpisodes)
            .putBoolean(KEY_FADE, settings.sleepFade)
            .putInt(KEY_STANDBY, if (settings.standbyKeycode == 26) 26 else 223)
            .commit()
    }
}
