package dev.voicebot.tv.player

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.library.HistoryEntry
import dev.voicebot.tv.library.KIND_FILM
import dev.voicebot.tv.library.KIND_YOUTUBE
import dev.voicebot.tv.library.LibraryLaunch
import dev.voicebot.tv.library.LibraryRules
import dev.voicebot.tv.transport.HttpTransport
import java.net.HttpURLConnection
import java.net.URL

/**
 * Talks to the on-box root helper at `http://127.0.0.1:8788`. When that helper
 * is down, media keys go through an active media session if this app is an
 * enabled notification listener. Volume falls back to the music stream.
 */
internal class PlayerControl(
    private val context: Context,
    private val baseUrl: String = DEFAULT_BASE,
) {
    private var closed: ClosedPlay? = null
    fun perform(command: PlayerCommand): String {
        if (command is PlayerCommand.Close) captureClosed()
        if (command is PlayerCommand.Resume) {
            when (val hit = resumePausedOrReopen()) {
                is ResumeHit.Handled -> return hit.message
                ResumeHit.Miss -> Unit
            }
        }
        val remote = fetch(PlayerQueries.of(command))
        if (remote != null) {
            Log.i(Logx.TAG, "Player helper ok=${remote.ok} approx=${remote.approx} method=${remote.method ?: "-"} state=${remote.state ?: "-"}")
            if (!PlayerMessages.accepted(remote)) return PlayerMessages.denied(command)
            return fromBody(command, remote)
        }
        Log.w(Logx.TAG, "Player helper unreachable for ${command.javaClass.simpleName}")
        fromSession(command)?.let { return it }
        if (command is PlayerCommand.Volume && adjustVolume(command)) {
            Log.i(Logx.TAG, "Player volume via AudioManager dir=${command.dir} steps=${command.steps}")
            return PlayerCommands.label(command)
        }
        return PlayerMessages.FAILED
    }

    /**
     * Play if the helper says paused. If the video was closed less than 30 minutes ago
     * and nothing is playing, open it again. [ResumeHit.Miss] means the caller should keep going.
     */
    fun resumePausedOrReopen(): ResumeHit {
        val status = fetch("action=status")
        val state = status?.state
        if (LibraryRules.resumePaused(state)) {
            val remote = fetch(PlayerQueries.of(PlayerCommand.Resume))
            if (remote == null) return ResumeHit.Miss
            if (!PlayerMessages.accepted(remote)) {
                return ResumeHit.Handled(PlayerMessages.denied(PlayerCommand.Resume))
            }
            return ResumeHit.Handled(PlayerCommands.label(PlayerCommand.Resume))
        }
        val saved = closed
        if (saved != null && PlayerResume.shouldReopen(state, saved.at, System.currentTimeMillis())) {
            if (reopen(saved)) return ResumeHit.Handled(PlayerCommands.label(PlayerCommand.Resume))
        }
        return ResumeHit.Miss
    }

    fun readStatus(): ControlBody? = fetch("action=status")

    fun seekAbsolute(ms: Long): ControlBody? = fetch("action=seek&to_ms=$ms")

    fun key(code: Int): ControlBody? = fetch("action=key&code=$code")

    private fun fromBody(command: PlayerCommand, body: ControlBody): String {
        if (!body.ok) {
            if (command is PlayerCommand.Subtitles) return PlayerMessages.SUBTITLES
            return PlayerMessages.FAILED
        }
        if (command is PlayerCommand.Remaining || command is PlayerCommand.Elapsed) {
            return statusText(command, body.positionMs, body.durationMs, body.state)
        }
        return PlayerMessages.success(command, body)
    }

    private fun statusText(command: PlayerCommand, positionMs: Long?, durationMs: Long?, state: String?): String {
        if (state == "none" || positionMs == null) return PlayerMessages.NO_PLAYER
        if (command is PlayerCommand.Remaining) {
            val duration = durationMs ?: return PlayerMessages.NO_TIME
            return PlayerClock.remaining(positionMs, duration)
        }
        return PlayerClock.elapsed(positionMs)
    }

    private fun fetch(query: String): ControlBody? {
        val connection = (URL("$baseUrl/control?$query").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_MS
            readTimeout = readTimeoutMs(query)
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", HttpTransport.USER_AGENT)
        }
        return try {
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (text.isBlank()) null else ControlBodies.parse(text)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Player helper ${error.javaClass.simpleName}")
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun fromSession(command: PlayerCommand): String? {
        val controller = activeController() ?: return null
        val controls = controller.transportControls
        return try {
            when (command) {
                PlayerCommand.Pause -> {
                    controls.pause()
                    PlayerCommands.label(command)
                }
                PlayerCommand.Resume -> {
                    controls.play()
                    PlayerCommands.label(command)
                }
                PlayerCommand.PlayPause -> {
                    val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
                    if (playing) controls.pause() else controls.play()
                    PlayerCommands.label(command)
                }
                PlayerCommand.Stop, PlayerCommand.Close -> {
                    controls.stop()
                    PlayerCommands.label(command)
                }
                PlayerCommand.Next -> {
                    controls.skipToNext()
                    PlayerCommands.label(command)
                }
                PlayerCommand.Previous -> {
                    controls.skipToPrevious()
                    PlayerCommands.label(command)
                }
                is PlayerCommand.SeekDelta -> {
                    val position = controller.playbackState?.position ?: return null
                    controls.seekTo((position + command.deltaMs).coerceAtLeast(0))
                    PlayerCommands.label(command)
                }
                is PlayerCommand.SeekTo -> {
                    controls.seekTo(command.toMs)
                    PlayerCommands.label(command)
                }
                PlayerCommand.Remaining, PlayerCommand.Elapsed -> {
                    val position = controller.playbackState?.position
                    val duration = controller.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
                    statusText(command, position, duration, stateOf(controller))
                }
                is PlayerCommand.Volume -> null
                is PlayerCommand.Subtitles -> {
                    val action = controller.playbackState?.customActions?.firstOrNull { candidate ->
                        val name = "${candidate.action} ${candidate.name}"
                        name.contains("sub", true) ||
                            name.contains("caption", true) ||
                            name.contains("субтитр", true)
                    }
                    if (action == null) PlayerMessages.SUBTITLES
                    else {
                        controls.sendCustomAction(action, action.extras ?: android.os.Bundle())
                        PlayerCommands.label(command)
                    }
                }
            }
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Media session command failed", error)
            null
        }
    }

    private fun activeController(): MediaController? {
        val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?: return null
        if (!enabled.contains(context.packageName)) return null
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return null
        val component = ComponentName(context, PlayerNotificationListener::class.java)
        return try {
            manager.getActiveSessions(component).firstOrNull()
        } catch (error: SecurityException) {
            Log.w(Logx.TAG, "Notification listener is not allowed to read media sessions", error)
            null
        }
    }

    private fun stateOf(controller: MediaController): String {
        return when (controller.playbackState?.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            else -> "none"
        }
    }

    private fun adjustVolume(command: PlayerCommand.Volume): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val direction = when (command.dir) {
            "down" -> AudioManager.ADJUST_LOWER
            "mute" -> AudioManager.ADJUST_MUTE
            "unmute" -> AudioManager.ADJUST_UNMUTE
            else -> AudioManager.ADJUST_RAISE
        }
        return try {
            repeat(command.steps.coerceIn(1, 20)) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
            }
            true
        } catch (error: Exception) {
            Log.w(Logx.TAG, "AudioManager volume failed", error)
            false
        }
    }

    private fun captureClosed() {
        val status = fetch("action=status") ?: return
        if (!status.ok) return
        if (status.state != "playing" && status.state != "paused") return
        val url = LibraryRules.playableUrl(status.url)
            ?: LibraryRules.youtubeWatch(status.videoId).takeIf { LibraryRules.isSmartTube(status.packageName) }
        closed = ClosedPlay(
            packageName = status.packageName,
            url = url,
            positionMs = status.positionMs ?: 0L,
            title = status.title,
            at = System.currentTimeMillis(),
        )
    }

    private fun reopen(saved: ClosedPlay): Boolean {
        val pkg = saved.packageName
        val smart = pkg?.contains("smarttube", ignoreCase = true) == true
        val rawUrl = saved.url?.takeIf { it.isNotBlank() }
        val url = if (smart && rawUrl != null) PlayerResume.withTime(rawUrl, saved.positionMs) else rawUrl
        val title = saved.title?.takeIf { LibraryRules.keepPlayTitle(it) } ?: rawUrl?.let { "Видео" } ?: return false
        return LibraryLaunch.open(
            context,
            HistoryEntry(
                id = "resume-closed",
                title = title,
                packageName = pkg,
                openUrl = url,
                positionMs = saved.positionMs,
                kind = if (smart) KIND_YOUTUBE else KIND_FILM,
            ),
        )
    }

    private data class ClosedPlay(
        val packageName: String?,
        val url: String?,
        val positionMs: Long,
        val title: String?,
        val at: Long,
    )

    companion object {
        const val DEFAULT_BASE = "http://127.0.0.1:8788"
        const val CONNECT_MS = 4_000
        const val READ_MS = 5_000
        const val SEEK_READ_MS = 18_000

        /** Paced seeks answer after the key sequence. Status, pause, and volume stay short. */
        fun readTimeoutMs(query: String): Int {
            return if (query.startsWith("action=seek")) SEEK_READ_MS else READ_MS
        }
    }
}

internal sealed class ResumeHit {
    data class Handled(val message: String) : ResumeHit()
    data object Miss : ResumeHit()
}
