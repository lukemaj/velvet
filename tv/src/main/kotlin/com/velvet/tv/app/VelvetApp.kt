package com.velvet.tv.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import com.velvet.core.data.DefaultVelvetDataClient
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.fake.GeneratedArtFetcher
import com.velvet.feature.api.SourcePicks
import com.velvet.feature.api.SourcePick
import com.velvet.tv.app.data.ResumeStorage
import com.velvet.tv.app.data.AccountOwner
import com.velvet.tv.app.data.RealData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * What lives as long as the process: one data client, one adapter over it and
 * one resume store. An activity that is recreated gets the same instances, so
 * there is never a second database connection or a second sync running.
 */
class AppGraph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** For short clean-up work that must finish after a screen has gone. */
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resume: ResumeStorage by lazy {
        ResumeStorage(context).also { storage -> background.launch { runCatching { storage.cleanAll() } } }
    }

    /** Keeps positions only: no source address, header or resolved URL is ever written through it. */
    val resumeRows: PlaybackResumeDao get() = resume.rows
    val client: DefaultVelvetDataClient by lazy { DefaultVelvetDataClient.create(context) }
    private val sourcePicks = StoredSourcePicks(context) { real.accountScope }
    val real: RealData by lazy {
        RealData(
            client, scope, sourcePicks,
            onAccountGone = { departing -> accountGone(departing, sourcePicks, resume, background) },
            owner = StoredAccountOwner(context),
        ).also { real ->
            // The launcher's Watch Next row follows the account: emptied when it leaves, and
            // brought up to date when it has synced and whenever playback pauses or ends. The
            // latest list always wins; an older one still being written is abandoned.
            val publisher = WatchNextPublisher(context)
            scope.launch { real.watchNext.collectLatest { publisher.sync(it) } }
        }
    }
}

/**
 * An account left this TV for good (it signed out, or another took its place):
 * what the app kept for that account outside the data layer goes, namely where
 * each title stopped and which sources were chosen by hand.
 */
fun accountGone(departing: String, picks: StoredSourcePicks, resume: ResumeStorage, background: CoroutineScope): Job {
    // Named by the account that left, not by whoever is signed in when this gets to run.
    return background.launch {
        picks.clear(departing)
        runCatching { resume.deleteFor(departing) }
    }
}

/** Which account's stored data this TV holds, kept across restarts as a short hash of the account id. */
class StoredAccountOwner(context: Context) : AccountOwner {
    private val prefs = context.getSharedPreferences("account_owner", Context.MODE_PRIVATE)
    override var scope: String?
        get() = prefs.getString("scope", null)
        set(value) = prefs.edit().putString("scope", value).apply()
}

/**
 * The viewer's manual source choices, kept in app-private storage so they
 * survive a restart: one short entry per account and title. An entry holds
 * two short hashes and labels, never an address.
 */
class StoredSourcePicks(context: Context, private val accountScope: () -> String) : SourcePicks {
    private val prefs = context.getSharedPreferences("source_picks", Context.MODE_PRIVATE)
    private fun key(titleId: String) = "${accountScope()}|$titleId"
    override fun pickFor(titleId: String): SourcePick? = decodePick(prefs.getString(key(titleId), null))
    override fun remember(titleId: String, pick: SourcePick) = prefs.edit().putString(key(titleId), encodePick(pick)).apply()
    /** Forgets one account's choices. */
    fun clear(accountScope: String) {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("$accountScope|") }.forEach { edit.remove(it) }
        edit.apply()
    }
}

/** A pick as one stored line: the exact stream's fingerprint, a tab, the group. */
fun encodePick(pick: SourcePick): String = "${pick.exact.orEmpty()}\t${pick.group}"

/** Null for nothing stored and for an entry from before picks named the exact stream. */
fun decodePick(stored: String?): SourcePick? {
    val cut = stored?.indexOf('\t') ?: return null
    if (cut < 0) return null
    return SourcePick(stored.substring(0, cut).takeIf { it.isNotEmpty() }, stored.substring(cut + 1))
}

class VelvetApp : Application(), SingletonImageLoader.Factory {
    val graph: AppGraph by lazy { AppGraph(applicationContext) }

    /**
     * One image loader for the app. Its memory cache is capped at 32 MB, or
     * 24 MB on a low-RAM TV: a Home screen holds about 12 MB of artwork, so the
     * cap leaves room for the next screen without letting artwork grow with use.
     * Bitmaps are hardware bitmaps, decoded at the size they are drawn.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val lowRam = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        val capBytes = (if (lowRam) IMAGE_CACHE_LOW_RAM_MB else IMAGE_CACHE_MB) * 1024L * 1024L
        return ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(capBytes).build() }
            .allowHardware(true)
            .components {
                add(GeneratedArtFetcher.Factory())
                add(OkHttpNetworkFetcherFactory())
            }
            .build()
    }

    companion object {
        const val IMAGE_CACHE_MB = 32
        const val IMAGE_CACHE_LOW_RAM_MB = 24
    }
}
