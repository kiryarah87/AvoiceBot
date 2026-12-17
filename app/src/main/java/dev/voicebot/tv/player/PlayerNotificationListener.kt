package dev.voicebot.tv.player

import android.service.notification.NotificationListenerService

/** Present so [android.media.session.MediaSessionManager] can read the active player if the user enables it. */
class PlayerNotificationListener : NotificationListenerService()
