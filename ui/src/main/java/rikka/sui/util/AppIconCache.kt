/*
 * This file is part of Sui.
 *
 * Sui is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Sui is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Sui.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c) 2026 Sui Contributors
 */

package rikka.sui.util

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.widget.ImageView
import androidx.collection.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.appiconloader.AppIconLoader
import rikka.sui.BuildConfig
import rikka.sui.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

object AppIconCache : CoroutineScope {

    private class AppIconLruCache(maxSize: Int) : LruCache<String, Bitmap>(maxSize) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    override val coroutineContext: CoroutineContext get() = Dispatchers.Main

    private val lruCache: LruCache<String, Bitmap>

    private val dispatcher: CoroutineDispatcher

    private val appIconLoaders = ConcurrentHashMap<Int, AppIconLoader>()

    init {
        // Initialize app icon lru cache
        val maxMemory = Runtime.getRuntime().maxMemory() / 1024
        val availableCacheSize = (maxMemory / 4).toInt()
        lruCache = AppIconLruCache(availableCacheSize)

        // Initialize load icon scheduler
        val availableProcessorsCount = try {
            Runtime.getRuntime().availableProcessors()
        } catch (ignored: Exception) {
            1
        }
        val threadCount = 1.coerceAtLeast(availableProcessorsCount / 2)
        val loadIconExecutor: Executor = Executors.newFixedThreadPool(threadCount) { r ->
            Thread(r).apply {
                priority = Thread.MIN_PRIORITY
            }
        }
        dispatcher = loadIconExecutor.asCoroutineDispatcher()
    }

    fun dispatcher(): CoroutineDispatcher = dispatcher

    private fun get(packageName: String, userId: Int, size: Int): Bitmap? = lruCache["$packageName:$userId:$size"]

    private fun put(packageName: String, userId: Int, size: Int, bitmap: Bitmap) {
        lruCache.put("$packageName:$userId:$size", bitmap)
    }

    private fun remove(packageName: String, userId: Int, size: Int) {
        lruCache.remove("$packageName:$userId:$size")
    }

    private fun describeBitmap(bitmap: Bitmap): String {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var visiblePixels = 0
        var minAlpha = 255
        var maxAlpha = 0
        for (pixel in pixels) {
            val alpha = pixel ushr 24
            if (alpha != 0) visiblePixels++
            if (alpha < minAlpha) minAlpha = alpha
            if (alpha > maxAlpha) maxAlpha = alpha
        }
        return "${bitmap.width}x${bitmap.height} ${bitmap.config} " +
            "density=${bitmap.density} alpha=$minAlpha..$maxAlpha visible=$visiblePixels/${pixels.size}"
    }

    private fun loadIconBitmapDirect(context: Context, info: ApplicationInfo, size: Int): Bitmap {
        val drawable = info.loadUnbadgedIcon(context.packageManager)
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(bitmap))
        }
    }

    private fun loadIconBitmap(context: Context, info: ApplicationInfo, userId: Int, size: Int): Bitmap {
        val cachedBitmap = get(info.packageName, userId, size)
        if (cachedBitmap != null) {
            if (BuildConfig.DEBUG) {
                Log.i("AppIconCache", "cache-hit user=$userId package=${info.packageName} bitmap=${describeBitmap(cachedBitmap)}")
            }
            return cachedBitmap
        }

        val loader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appIconLoaders.computeIfAbsent(size) { _ ->
                AppIconLoader(
                    size,
                    AppIconUtil.shouldShrinkNonAdaptiveIcons(context),
                    object : ContextWrapper(context) {
                        override fun getApplicationContext(): Context = context
                    },
                )
            }
        } else {
            appIconLoaders[size] ?: AppIconLoader(
                size,
                AppIconUtil.shouldShrinkNonAdaptiveIcons(context),
                object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = context
                },
            ).also { newLoader ->
                appIconLoaders.putIfAbsent(size, newLoader)
            }
        }
        val bitmap = try {
            loader.loadIcon(info, false)
        } catch (e: android.content.res.Resources.NotFoundException) {
            if (BuildConfig.DEBUG) {
                Log.w(
                    "AppIconCache",
                    "AppIconLoader resource lookup failed for $userId:${info.packageName}; " +
                        "drawing the PackageManager icon directly",
                    e,
                )
            }
            loadIconBitmapDirect(context, info, size)
        }

        if (BuildConfig.DEBUG) {
            Log.i(
                "AppIconCache",
                "loaded user=$userId package=${info.packageName} bitmap=${describeBitmap(bitmap)} " +
                    "context=${context.packageName}/${context.javaClass.name} " +
                    "resources=${context.resources.javaClass.name} densityDpi=${context.resources.displayMetrics.densityDpi} " +
                    "infoIcon=${info.icon} sourceDir=${info.sourceDir}",
            )
        }
        put(info.packageName, userId, size, bitmap)
        return bitmap
    }

    @JvmStatic
    fun loadIconBitmapAsync(
        context: Context,
        info: ApplicationInfo,
        userId: Int,
        view: ImageView,
        size: Int,
    ): Job? {
        val cachedBitmap = get(info.packageName, userId, size)
        if (cachedBitmap != null) {
            if (BuildConfig.DEBUG) {
                Log.i(
                    "AppIconCache",
                    "bind-cache user=$userId package=${info.packageName} bitmap=${describeBitmap(cachedBitmap)} " +
                        "view=${view.width}x${view.height}",
                )
            }
            view.setImageBitmap(cachedBitmap)
            return null
        }

        view.setImageDrawable(null)

        return launch {
            val bitmap = try {
                withContext(dispatcher) {
                    loadIconBitmap(context, info, userId, size)
                }
            } catch (e: CancellationException) {
                // do nothing if canceled
                return@launch
            } catch (e: Throwable) {
                Log.w("AppIconCache", "Load icon for $userId:${info.packageName}", e)
                null
            }

            if (bitmap != null) {
                view.setImageBitmap(bitmap)
                if (BuildConfig.DEBUG) {
                    Log.i(
                        "AppIconCache",
                        "bound user=$userId package=${info.packageName} drawable=${view.drawable?.javaClass?.name} " +
                            "view=${view.width}x${view.height} bitmap=${bitmap.width}x${bitmap.height}",
                    )
                }
            } else {
                view.setImageBitmap(null)
            }
        }
    }
}
