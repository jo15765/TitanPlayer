package com.titanplayer.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

object Net {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.MINUTES)
        .callTimeout(3, TimeUnit.MINUTES)
        .build()

    // Shares dispatcher, tuned with a warm connection pool for zero-stall IPTV segment prefetching.
    val playerClient: OkHttpClient = client.newBuilder()
        .connectionPool(okhttp3.ConnectionPool(10, 5, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun get(
        url: String,
        userAgent: String?,
        referer: String?,
        username: String? = null,
        password: String? = null
    ): Response {
        val agent = userAgent?.trim().orEmpty().ifEmpty { "TitanPlayer/1.0" }
        val builder = Request.Builder().url(url).header("User-Agent", agent)
        val referrer = referer?.trim().orEmpty()
        if (referrer.startsWith("http://") || referrer.startsWith("https://")) builder.header("Referer", referrer)
        if (!username.isNullOrBlank() && !password.isNullOrEmpty()) {
            builder.header("Authorization", okhttp3.Credentials.basic(username, password))
        }
        val response = client.newCall(builder.build()).execute()
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw java.io.IOException("HTTP $code")
        }
        return response
    }
}
