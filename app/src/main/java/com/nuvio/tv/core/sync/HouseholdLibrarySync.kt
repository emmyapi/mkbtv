package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.repository.DiscoverSearchApi
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Singleton
class HouseholdLibrarySync @Inject constructor(
    private val preferences: LibraryPreferences,
    private val api: DiscoverSearchApi
) {
    val enabled get() = BuildConfig.MKBTV_DISCOVERY_ORIGIN.isNotBlank()
    private val mutex = Mutex()

    internal suspend fun synchronize(profile: Int): LibraryRemoteSyncResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            var pulled = false
            var pushed = 0
            do {
                val request = preferences.nativeRequest(profile)
                val reply = api.nativeLibrary(request)
                val complete = preferences.acceptNativeReply(request, reply)
                pushed += request.operations.size
                pulled = pulled || reply.snapshot != null
            } while (!complete)
            LibraryRemoteSyncResult(0, 0, pushed, 0, pulled, false)
        }
    }

    suspend fun observeForeground() {
        if (!enabled) return
        // Reevaluate on profile switches and when the profile addon finishes loading or is replaced.
        api.nativeLibraryProfile.collectLatest { profile ->
            if (profile == null) return@collectLatest
            var retryMs = 2_000L
            val edits = preferences.nativeEdits(profile)
            while (true) {
                val before = edits.first()
                val waitMs = try {
                    synchronize(profile)
                    retryMs = 2_000L
                    30_000L
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Exception bodies from HTTP clients can contain the bearer URL.
                    Log.w("HouseholdLibrary", "Library sync deferred for profile $profile")
                    retryMs.also { retryMs = (retryMs * 2).coerceAtMost(120_000L) }
                }
                withTimeoutOrNull(waitMs) { edits.first { it != before } }
            }
        }
    }
}
