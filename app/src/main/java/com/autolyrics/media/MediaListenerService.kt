package com.autolyrics.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MediaListenerService : NotificationListenerService() {

    private lateinit var sessionManager: MediaSessionManager

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            pickBestSession(controllers)
        }

    override fun onCreate() {
        super.onCreate()
        sessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        try {
            sessionManager.addOnActiveSessionsChangedListener(
                sessionsListener,
                ComponentName(this, MediaListenerService::class.java)
            )
            updateSessions()
        } catch (_: SecurityException) { }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        try {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) { }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        updateSessions()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}

    private fun updateSessions() {
        try {
            val controllers = sessionManager.getActiveSessions(
                ComponentName(this, MediaListenerService::class.java)
            )
            pickBestSession(controllers)
        } catch (_: SecurityException) { }
    }

    private fun pickBestSession(controllers: List<MediaController>?) = pickBestSession(this, controllers)

    companion object {
        /** True while the system has the notification listener bound. */
        @Volatile
        private var connected = false

        /**
         * Picks up the current media session without waiting for the listener, e.g. when the
         * Android Auto screen opens right after the app was (re)started, or while it shows "no
         * media". If the listener is not bound, also asks the system to rebind it so later
         * session changes keep arriving.
         */
        fun refresh(context: Context) {
            val component = ComponentName(context, MediaListenerService::class.java)
            try {
                val manager = context.getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
                pickBestSession(context, manager.getActiveSessions(component))
            } catch (_: SecurityException) {
                return // notification access not granted
            }
            if (!connected) {
                try {
                    requestRebind(component)
                } catch (_: Exception) { }
            }
        }

        /**
         * With Android Auto connected there are extra media sessions (Android Auto itself, Maps,
         * the Assistant...) that have no song. Prefer a session that is playing, then one that
         * has a song title, and only then any session: picking a session without a song leaves
         * the lyrics stuck on "play music to see the lyrics".
         */
        private fun pickBestSession(context: Context, controllers: List<MediaController>?) {
            val filtered = controllers?.filter { it.packageName != context.packageName }
            if (filtered.isNullOrEmpty()) {
                MediaTracker.getInstance(context).onMediaSessionChanged(null)
                return
            }
            val best = filtered.maxByOrNull { score(it) } ?: filtered.first()
            MediaTracker.getInstance(context).onMediaSessionChanged(best)
        }

        private fun score(controller: MediaController): Int {
            var score = 0
            when (controller.playbackState?.state) {
                PlaybackState.STATE_PLAYING -> score += 4
                PlaybackState.STATE_BUFFERING,
                PlaybackState.STATE_CONNECTING,
                PlaybackState.STATE_FAST_FORWARDING,
                PlaybackState.STATE_REWINDING,
                PlaybackState.STATE_SKIPPING_TO_NEXT,
                PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
                PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> score += 3
            }
            val metadata = controller.metadata
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            if (!title.isNullOrBlank()) score += 2
            return score
        }
    }
}
