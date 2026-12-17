package com.autolyrics.car

import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.autolyrics.R
import com.autolyrics.media.MediaListenerService
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.LyricsStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The only screen of the car app: an empty NavigationTemplate whose surface is drawn by
 * [LyricsSurfaceRenderer]. The template's action strip (required by NavigationTemplate)
 * holds the lyrics sync buttons. With plain (unsynced) lyrics a map action strip is added:
 * PAN, so Android Auto forwards finger drags to the surface, and up/down buttons for cars
 * without a touchscreen.
 */
class LyricsCarScreen(carContext: CarContext) : Screen(carContext) {

    private val tracker = MediaTracker.getInstance(carContext)
    private val renderer = LyricsSurfaceRenderer(carContext, tracker)
    private var plainMode = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(renderer)
                lifecycleScope.launch {
                    tracker.state
                        .map { it.status == LyricsStatus.PLAIN_ONLY && it.lines.isNotEmpty() }
                        .distinctUntilChanged()
                        .collect { plain ->
                            if (plain != plainMode) {
                                plainMode = plain
                                invalidate()
                            }
                        }
                }
                // While no song is detected, keep looking for the music app's session instead of
                // waiting for the notification listener (which may be unbound or have picked a
                // session without a song when Android Auto connected).
                lifecycleScope.launch {
                    repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            if (tracker.state.value.track == null) {
                                MediaListenerService.refresh(carContext)
                            }
                            delay(NO_MEDIA_RETRY_MS)
                        }
                    }
                }
            }

            override fun onStart(owner: LifecycleOwner) {
                renderer.start()
            }

            override fun onStop(owner: LifecycleOwner) = renderer.stop()

            override fun onDestroy(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
                renderer.release()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val strip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("−0.5s")
                    .setOnClickListener { tracker.adjustOffset(-500) }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setTitle("+0.5s")
                    .setOnClickListener { tracker.adjustOffset(500) }
                    .build()
            )
            // Text size (NavigationTemplate's action strip holds up to 4 actions).
            .addAction(
                Action.Builder()
                    .setTitle("A−")
                    .setOnClickListener { renderer.changeTextSize(-1) }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setTitle("A+")
                    .setOnClickListener { renderer.changeTextSize(1) }
                    .build()
            )
            .build()
        val builder = NavigationTemplate.Builder().setActionStrip(strip)
        if (plainMode) {
            builder.setMapActionStrip(
                ActionStrip.Builder()
                    .addAction(Action.PAN)
                    .addAction(iconAction(R.drawable.ic_car_scroll_up) { renderer.scrollPage(-1) })
                    .addAction(iconAction(R.drawable.ic_car_scroll_down) { renderer.scrollPage(1) })
                    .build()
            )
        }
        return builder.build()
    }

    private fun iconAction(icon: Int, onClick: () -> Unit): Action =
        Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, icon)).build())
            .setOnClickListener(onClick)
            .build()

    private companion object {
        const val NO_MEDIA_RETRY_MS = 3000L
    }
}
