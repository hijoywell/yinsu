package com.yinsu.app

import android.app.Application
import android.os.Build
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.video.VideoFrameDecoder
import com.yinsu.app.data.local.LocalThumbFetcher
import com.yinsu.app.data.local.LocalThumbKeyer
import com.yinsu.app.data.remote.ApiClient
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import javax.inject.Inject

@HiltAndroidApp
class YinsuApp : Application(), SingletonImageLoader.Factory {

    @Inject
    lateinit var apiClient: ApiClient

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val coilOkHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val tok = apiClient.currentToken()
                val next = if (tok.isNotEmpty() && req.header("Authorization") == null) {
                    req.newBuilder().header("Authorization", "Bearer $tok").build()
                } else {
                    req
                }
                chain.proceed(next)
            }
            .build()

        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { coilOkHttp }))
                add(LocalThumbKeyer())
                add(LocalThumbFetcher.Factory(this@YinsuApp))
                add(VideoFrameDecoder.Factory())
                if (Build.VERSION.SDK_INT >= 28) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(200L * 1024 * 1024)
                    .build()
            }
            .build()
    }
}
