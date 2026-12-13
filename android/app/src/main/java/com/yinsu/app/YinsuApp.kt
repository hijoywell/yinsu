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
import com.yinsu.app.data.local.OfflinePlaceNames
import com.yinsu.app.data.local.LocalThumbKeyer
import com.yinsu.app.data.remote.ApiClient
import com.yinsu.app.data.remote.CLOUD_GALLERY_PORT
import com.yinsu.app.data.remote.CLOUD_GALLERY_THUMB_PATH
import dagger.hilt.android.HiltAndroidApp
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit
import okio.Path.Companion.toOkioPath
import javax.inject.Inject

@HiltAndroidApp
class YinsuApp : Application(), SingletonImageLoader.Factory {

    @Inject
    lateinit var apiClient: ApiClient

    @Inject
    internal lateinit var offlinePlaces: OfflinePlaceNames

    override fun onCreate() {
        super.onCreate()
        // Reverse geocoding has to work without network (the device hotspot has none), so the
        // bundled city table is parsed once here instead of on the first search.
        Thread { offlinePlaces.warm() }.start()
    }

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

        // Keep original photos, video, local images, and device scenes on the existing loader path.
        val galleryThumbClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val auth = apiClient.galleryThumbnailAuthorization(request.url)
                    ?: throw IOException("No paired session for gallery thumbnail")
                chain.proceed(request.newBuilder().header("Authorization", auth).build())
            }
            .build()
        val imageCalls = Call.Factory { request ->
            if (request.url.port == CLOUD_GALLERY_PORT && request.url.encodedPath == CLOUD_GALLERY_THUMB_PATH) {
                galleryThumbClient.newCall(request)
            } else {
                coilOkHttp.newCall(request)
            }
        }
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { imageCalls }))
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
