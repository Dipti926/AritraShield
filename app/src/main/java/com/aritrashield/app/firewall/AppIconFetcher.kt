package com.aritrashield.app.firewall

import android.content.pm.PackageManager
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.request.Options

data class AppIconKey(val packageName: String)

/**
 * Custom Coil [Fetcher] that loads Android app icons asynchronously off the main thread
 * using [PackageManager.getApplicationIcon].
 */
class AppIconFetcher(
    private val data: AppIconKey,
    private val packageManager: PackageManager
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val drawable = runCatching {
            packageManager.getApplicationIcon(data.packageName)
        }.getOrNull() ?: return null

        return DrawableResult(
            drawable = drawable,
            isSampled = false,
            dataSource = DataSource.DISK
        )
    }

    class Factory(private val packageManager: PackageManager) : Fetcher.Factory<AppIconKey> {
        override fun create(
            data: AppIconKey,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = AppIconFetcher(data, packageManager)
    }
}
