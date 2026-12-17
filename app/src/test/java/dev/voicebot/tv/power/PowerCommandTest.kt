package dev.voicebot.tv.power

import dev.voicebot.tv.library.LibraryCommands
import dev.voicebot.tv.player.PlayerCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerCommandTest {
    @Test
    fun timedPhrases() {
        assertEquals(40 * MIN, delay("выключи через 40 минут"))
        assertEquals(30 * MIN, delay("выключи через полчаса"))
        assertEquals(60 * MIN, delay("выключи через час"))
        assertEquals(90 * MIN, delay("выключи через полтора часа"))
        assertEquals(30 * MIN, delay("таймер сна на 30 минут"))
        assertEquals(30 * MIN, delay("таймер сна на полчаса"))
        assertEquals(120 * MIN, delay("выключи через два часа"))
        assertEquals(45 * MIN, delay("выключи через сорок пять минут"))
        assertEquals(135 * MIN, delay("выключи через 2 часа 15 минут"))
        assertEquals(60 * MIN, delay("Выключи через час, пожалуйста"))
    }

    @Test
    fun afterCancelStatusAndPower() {
        assertTrue(PowerCommands.parse("выключи после серии") is PowerCommand.AfterMedia)
        assertTrue(PowerCommands.parse("выключи после фильма") is PowerCommand.AfterMedia)
        assertTrue(PowerCommands.parse("выключи когда закончится") is PowerCommand.AfterMedia)
        assertTrue(PowerCommands.parse("сколько до выключения") is PowerCommand.Status)
        assertTrue(PowerCommands.parse("отмени таймер") is PowerCommand.Cancel)
        assertTrue(PowerCommands.parse("не выключай") is PowerCommand.Cancel)
        assertTrue(PowerCommands.parse("отмена") is PowerCommand.Cancel)
        assertTrue(PowerCommands.parse("выключи") is PowerCommand.Standby)
        assertTrue(PowerCommands.parse("выключи всё") is PowerCommand.Standby)
        assertTrue(PowerCommands.parse("выключи приставку") is PowerCommand.Standby)
        assertTrue(PowerCommands.parse("выключи проектор") is PowerCommand.Standby)
        assertTrue(PowerCommands.parse("включи проектор") is PowerCommand.Wake)
        assertTrue(PowerCommands.parse("включи телевизор") is PowerCommand.Wake)
    }

    @Test
    fun soundSubtitlesAndAppsStayFree() {
        assertNull(PowerCommands.parse("выключи звук"))
        assertNull(PowerCommands.parse("выключи субтитры"))
        assertNull(PowerCommands.parse("включи звук"))
        assertNull(PowerCommands.parse("включи субтитры"))
        assertNull(PowerCommands.parse("включи ютуб"))
        assertNull(PowerCommands.parse("продолжи"))
        assertNull(PowerCommands.parse("что посмотреть"))
        assertTrue(PlayerCommands.parse("выключи звук") is dev.voicebot.tv.player.PlayerCommand.Volume)
        assertTrue(PlayerCommands.parse("продолжи") is dev.voicebot.tv.player.PlayerCommand.Resume)
        assertTrue(LibraryCommands.parse("что посмотреть") is dev.voicebot.tv.library.LibraryCommand.Show)
    }

    @Test
    fun labels() {
        assertEquals("🌙 Выключу через 23 мин", PowerCommands.statusText(23 * MIN, false))
        assertEquals("🌙 После серии", PowerCommands.statusText(null, true))
        assertEquals("Таймер не стоит", PowerCommands.statusText(null, false))
        assertEquals("Выключаю через 60 с — скажи «не выключай»", PowerCommands.warning(60))
        assertEquals("Выключаю через 5… (нажми микрофон — отмена)", PowerCommands.countdown(5))
    }

    @Test
    fun remainingUnderTwentySecondsFires() {
        val watch = AfterWatch(startedAt = 0L, packageName = "org.player")
        val signal = AfterMedia.tick(watch, 1_000L, "playing", "org.player", 100_000L, 119_000L)
        assertTrue(signal is AfterSignal.Fire)
    }

    @Test
    fun stillPlayingDoesNotFire() {
        val watch = AfterWatch(startedAt = 0L)
        val signal = AfterMedia.tick(watch, 1_000L, "playing", "org.player", 10_000L, 120_000L)
        assertTrue(signal is AfterSignal.Keep)
    }

    @Test
    fun pauseAfterTheEndFiresOnceAMinutePassed() {
        var watch = AfterWatch(startedAt = 0L, packageName = "org.player")
        val near = AfterMedia.tick(watch, 1_000L, "playing", "org.player", 50_000L, 100_000L)
        watch = (near as AfterSignal.Keep).watch
        assertTrue(watch.sawNearEnd)
        val paused = AfterMedia.tick(watch, 2_000L, "paused", "org.player", 50_000L, 100_000L)
        watch = (paused as AfterSignal.Keep).watch
        val later = AfterMedia.tick(watch, 2_000L + 61_000L, "none", "org.player", 0L, 0L)
        assertTrue(later is AfterSignal.Fire)
    }

    @Test
    fun aShortPauseNearTheEndWaits() {
        val watch = AfterWatch(startedAt = 0L, packageName = "org.player", sawNearEnd = true, leftPlayingAt = 10_000L)
        val signal = AfterMedia.tick(watch, 40_000L, "paused", "org.player", 80_000L, 100_000L)
        assertTrue(signal is AfterSignal.Keep)
    }

    @Test
    fun packageChangeFires() {
        val watch = AfterWatch(startedAt = 0L, packageName = "org.player")
        val signal = AfterMedia.tick(watch, 5_000L, "playing", "other.app", 1_000L, 100_000L)
        assertTrue(signal is AfterSignal.Fire)
    }

    @Test
    fun blankPackageDoesNotCountAsAChange() {
        val watch = AfterWatch(startedAt = 0L, packageName = "org.player")
        val signal = AfterMedia.tick(watch, 5_000L, "playing", "", 1_000L, 100_000L)
        assertTrue(signal is AfterSignal.Keep)
    }

    @Test
    fun fourHourCapFires() {
        val watch = AfterWatch(startedAt = 0L, packageName = "org.player")
        val signal = AfterMedia.tick(watch, AfterMedia.CAP_MS, "playing", "org.player", 1_000L, 100_000L)
        assertTrue(signal is AfterSignal.Fire)
    }

    @Test
    fun pauseFarFromTheEndDoesNotFire() {
        val watch = AfterWatch(startedAt = 0L, packageName = "org.player")
        val signal = AfterMedia.tick(watch, 90_000L, "paused", "org.player", 1_000L, 100_000L)
        assertTrue(signal is AfterSignal.Keep)
    }

    private fun delay(phrase: String): Long {
        val command = PowerCommands.parse(phrase) as PowerCommand.In
        return command.delayMs
    }

    private companion object {
        const val MIN = 60_000L
    }
}
