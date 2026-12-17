package com.autolyrics

import android.app.Application
import com.autolyrics.media.MediaTracker

class AutoLyricsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Android Auto binds LyricsBrowserService by itself when it needs it. Starting it from
        // here (or on boot) did nothing: Android 8+ refuses background service starts.
        MediaTracker.init(this)
    }
}
