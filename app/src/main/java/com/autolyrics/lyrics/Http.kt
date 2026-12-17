package com.autolyrics.lyrics

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** One HTTP client (shared connection pool and threads) for all lyrics sources. */
object Http {

    /** Identifies the app to the lyrics services, as LRCLIB asks clients to do. */
    const val USER_AGENT = "FloatyCar-Lyrics/2.1 (Android)"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build())
        }
        .build()
}
