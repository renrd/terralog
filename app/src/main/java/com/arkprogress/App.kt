package com.arkprogress

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.arkprogress.data.Catalog
import com.arkprogress.data.ProgressStore
import java.io.File

class App : Application() {

    /** 本机进度存储（JSON，原子写入）。 */
    val progress: ProgressStore by lazy { ProgressStore(File(filesDir, "progress.json")) }

    @Volatile
    private var catalogCache: Catalog? = null

    /**
     * 当前使用的剧情目录：优先用运行时从 PRTS 更新下来的目录，
     * 没有或损坏时回退到 assets 里的内置目录。
     */
    val catalog: Catalog
        get() {
            catalogCache?.let { return it }
            synchronized(this) {
                catalogCache?.let { return it }
                val loaded = loadCatalog()
                catalogCache = loaded
                return loaded
            }
        }

    val hasRemoteCatalog: Boolean
        get() = File(filesDir, REMOTE_CATALOG).exists()

    fun reloadCatalog() {
        synchronized(this) { catalogCache = null }
    }

    private fun loadCatalog(): Catalog {
        val remote = File(filesDir, REMOTE_CATALOG)
        if (remote.exists()) {
            runCatching { remote.inputStream().use { Catalog.load(it) } }
                .getOrNull()
                ?.takeIf { it.stories.isNotEmpty() }
                ?.let { return it }
        }
        return assets.open(ASSET_CATALOG).use { Catalog.load(it) }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // 预热目录，避免首屏卡顿；失败无所谓，真正读取时会回退。
        Thread { runCatching { catalog } }.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "悬浮窗",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持剧情进度悬浮窗运行"
                setShowBadge(false)
            }
            nm?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "overlay"
        const val ASSET_CATALOG = "catalog.json"
        const val REMOTE_CATALOG = "catalog_remote.json"

        fun of(context: android.content.Context): App =
            context.applicationContext as App
    }
}
