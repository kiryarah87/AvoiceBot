package dev.voicebot.tv.power

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.overlay.ChatOverlayService
import dev.voicebot.tv.player.PlayerCommand
import dev.voicebot.tv.player.PlayerControl
import dev.voicebot.tv.player.PlayerMessages
import java.util.concurrent.Executors

/**
 * Sleep timer held by the warm service. It survives the panel closing and does
 * not survive a reboot. The handler is the clock; an exact alarm is only a backup.
 */
internal class SleepClock(
    private val context: Context,
    private val main: Handler,
    private val player: PlayerControl,
    private val show: (String, Long) -> Unit,
    private val update: (String) -> Unit,
) {
    private val jobs = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-sleep").apply { isDaemon = true }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON) restoreVolume()
        }
    }
    private var phase = Phase.IDLE
    private var token = 0
    private var fireAt = 0L
    private var warningAt = 0L
    private var after: AfterWatch? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(screen, filter)
            }
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Screen-on receiver was not registered", error)
        }
        val interactive = context.getSystemService(PowerManager::class.java)?.isInteractive == true
        if (interactive) restoreVolume()
    }

    fun stop() {
        token += 1
        phase = Phase.IDLE
        main.removeCallbacks(tick)
        cancelAlarm()
        try {
            context.unregisterReceiver(screen)
        } catch (_: Exception) {
        }
        jobs.shutdownNow()
    }

    fun handle(command: PowerCommand) {
        when (command) {
            is PowerCommand.In -> armTimed(command.delayMs)
            PowerCommand.AfterMedia -> armAfter()
            PowerCommand.Status -> showStatus()
            PowerCommand.Cancel -> {
                if (phase == Phase.IDLE) show("Таймер не стоит", 2_000L)
                else {
                    disarm(true)
                    show("Не выключаю", 2_000L)
                }
            }
            PowerCommand.Standby -> armCountdown()
            PowerCommand.Wake -> wake()
        }
    }

    /** A mic press during the warning, the 5 second countdown, or the fade. */
    fun cancelByMic(): Boolean {
        if (phase != Phase.WARNING && phase != Phase.COUNTDOWN && phase != Phase.FADING) return false
        disarm(true)
        show("Не выключаю", 2_000L)
        return true
    }

    fun blocking(): Boolean {
        return phase == Phase.WARNING || phase == Phase.COUNTDOWN || phase == Phase.FADING
    }

    fun onAlarm() {
        val now = SystemClock.elapsedRealtime()
        when (phase) {
            Phase.TIMED -> if (now >= warningAt) startWarning((fireAt - now).coerceAtLeast(1_000L))
            Phase.AFTER -> {
                val watch = after ?: return
                if (now - watch.startedAt >= AfterMedia.CAP_MS) startWarning(60_000L)
            }
            else -> Unit
        }
    }

    private fun armTimed(delayMs: Long) {
        disarm(phase == Phase.FADING || phase == Phase.WARNING || phase == Phase.COUNTDOWN)
        val now = SystemClock.elapsedRealtime()
        fireAt = now + delayMs
        if (delayMs <= 60_000L) {
            startWarning(delayMs)
            return
        }
        phase = Phase.TIMED
        warningAt = fireAt - 60_000L
        show(PowerCommands.statusText(delayMs, false), 4_000L)
        main.removeCallbacks(tick)
        main.postDelayed(tick, warningAt - now)
        armAlarm(warningAt - now)
    }

    private fun armAfter() {
        disarm(phase == Phase.FADING || phase == Phase.WARNING || phase == Phase.COUNTDOWN)
        phase = Phase.AFTER
        after = AfterWatch(SystemClock.elapsedRealtime())
        show(PowerCommands.statusText(null, true), 4_000L)
        armAlarm(AfterMedia.CAP_MS)
        main.removeCallbacks(tick)
        main.post(tick)
    }

    private fun armCountdown() {
        disarm(true)
        phase = Phase.COUNTDOWN
        fireAt = SystemClock.elapsedRealtime() + 5_000L
        show(PowerCommands.countdown(5), 0L)
        main.removeCallbacks(tick)
        main.postDelayed(tick, 1_000L)
    }

    private fun showStatus() {
        val now = SystemClock.elapsedRealtime()
        when (phase) {
            Phase.AFTER -> show(PowerCommands.statusText(null, true), 4_000L)
            Phase.TIMED -> show(PowerCommands.statusText((fireAt - now).coerceAtLeast(0L), false), 4_000L)
            Phase.WARNING -> update(PowerCommands.warning(secondsLeft()))
            Phase.COUNTDOWN -> update(PowerCommands.countdown(secondsLeft()))
            Phase.FADING -> update("Выключаю")
            Phase.IDLE -> show("Таймер не стоит", 2_000L)
        }
    }

    private fun wake() {
        jobs.execute {
            try {
                player.key(WAKE_CODE)
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Wake key failed", error)
            }
        }
        show("Включаю проектор", 2_000L)
    }

    private val tick = Runnable {
        when (phase) {
            Phase.TIMED -> if (SystemClock.elapsedRealtime() >= warningAt) startWarning(60_000L)
            Phase.AFTER -> pollAfter()
            Phase.WARNING -> count(PowerCommands::warning) { beginSequence() }
            Phase.COUNTDOWN -> count(PowerCommands::countdown) { beginSequence() }
            else -> Unit
        }
    }

    private fun count(label: (Int) -> String, done: () -> Unit) {
        val left = secondsLeft()
        if (left <= 0) {
            done()
            return
        }
        update(label(left))
        main.postDelayed(tick, 1_000L)
    }

    private fun secondsLeft(): Int {
        val left = fireAt - SystemClock.elapsedRealtime()
        if (left <= 0L) return 0
        return ((left + 999L) / 1_000L).toInt()
    }

    private fun startWarning(ms: Long) {
        if (phase == Phase.WARNING || phase == Phase.COUNTDOWN || phase == Phase.FADING) return
        phase = Phase.WARNING
        after = null
        fireAt = SystemClock.elapsedRealtime() + ms
        show(PowerCommands.warning(secondsLeft().coerceAtLeast(1)), 0L)
        main.removeCallbacks(tick)
        main.postDelayed(tick, 1_000L)
    }

    private fun pollAfter() {
        val gen = token
        jobs.execute {
            val body = try {
                player.readStatus()
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Sleep status failed", error)
                null
            }
            main.post {
                if (gen != token || phase != Phase.AFTER) return@post
                val watch = after ?: return@post
                val signal = AfterMedia.tick(
                    watch = watch,
                    now = SystemClock.elapsedRealtime(),
                    state = body?.state,
                    packageName = body?.packageName,
                    positionMs = body?.positionMs ?: 0L,
                    durationMs = body?.durationMs ?: 0L,
                )
                when (signal) {
                    is AfterSignal.Keep -> {
                        after = signal.watch
                        main.postDelayed(tick, 15_000L)
                    }
                    AfterSignal.Fire -> startWarning(60_000L)
                }
            }
        }
    }

    private fun beginSequence() {
        if (phase == Phase.FADING) return
        phase = Phase.FADING
        val gen = token
        main.removeCallbacks(tick)
        cancelAlarm()
        val settings = SettingsStore.read(context)
        val fade = settings.sleepFade
        val code = if (settings.standbyKeycode == 26) 26 else 223
        jobs.execute {
            if (fade) {
                repeat(8) {
                    if (gen != token) return@execute
                    val lowered = try {
                        player.perform(PlayerCommand.Volume("down", 1)) != PlayerMessages.FAILED
                    } catch (error: Exception) {
                        Log.w(Logx.TAG, "Sleep fade step failed", error)
                        false
                    }
                    if (gen != token) return@execute
                    if (lowered) {
                        val steps = SettingsStore.volumeSteps(context) + 1
                        SettingsStore.setVolumeSteps(context, steps)
                    }
                    try {
                        Thread.sleep(3_000L)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                }
            }
            if (gen != token) return@execute
            try {
                player.perform(PlayerCommand.Pause)
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Sleep pause failed", error)
            }
            try {
                player.key(code)
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Sleep key failed", error)
            }
            main.post {
                if (gen != token) return@post
                phase = Phase.IDLE
                show("Выключаю", 2_000L)
            }
        }
    }

    private fun disarm(restore: Boolean) {
        token += 1
        phase = Phase.IDLE
        after = null
        fireAt = 0L
        warningAt = 0L
        main.removeCallbacks(tick)
        cancelAlarm()
        if (restore) restoreVolume()
    }

    private fun restoreVolume() {
        if (phase == Phase.FADING) return
        val steps = SettingsStore.volumeSteps(context)
        if (steps <= 0) return
        SettingsStore.setVolumeSteps(context, 0)
        jobs.execute {
            try {
                player.perform(PlayerCommand.Volume("up", steps))
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Volume restore failed", error)
                SettingsStore.setVolumeSteps(context, steps)
            }
        }
    }

    private fun armAlarm(delayMs: Long) {
        if (delayMs <= 0L) return
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val at = SystemClock.elapsedRealtime() + delayMs
        try {
            val exact = Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()
            if (!exact) return
            alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending())
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Sleep alarm was not set", error)
        }
    }

    private fun cancelAlarm() {
        try {
            context.getSystemService(AlarmManager::class.java)?.cancel(pending())
        } catch (_: Exception) {
        }
    }

    private fun pending(): PendingIntent {
        val intent = Intent(context, ChatOverlayService::class.java).setAction(Actions.SLEEP)
        return PendingIntent.getService(
            context,
            71,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private enum class Phase { IDLE, TIMED, AFTER, WARNING, COUNTDOWN, FADING }

    private companion object {
        const val WAKE_CODE = 224
    }
}
