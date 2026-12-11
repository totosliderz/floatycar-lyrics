package com.autolyrics.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/**
 * Full-screen lyrics view for Android Auto.
 *
 * Declared as a *navigation* app because that is the only Android Auto category that gets a
 * free drawing surface; media apps are rendered by Android Auto's own fixed template. This is
 * meant for personal / sideloaded use (Android Auto "Unknown sources"): Google Play would not
 * accept it as a navigation app.
 */
class LyricsCarAppService : CarAppService() {

    // Personal build: accept any Android Auto host (phone app, DHU).
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = LyricsCarScreen(carContext)
    }
}
