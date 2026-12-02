package org.fivesevenfive.wearvian.comms

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.fivesevenfive.wearvian.util.logi
import org.fivesevenfive.wearvian.util.logw
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/** Whether the paired phone has the companion app, as far as the Wear Data Layer can tell. */
enum class CompanionStatus {
    /** A node advertises the companion's capability. */
    INSTALLED,

    /** A phone is connected, but nothing advertises the companion's capability. */
    NOT_INSTALLED,

    /** No phone is connected, so we can't tell. */
    NO_PHONE,

    /** The Data Layer query failed. */
    UNKNOWN,
    ;

    companion object {
        /** Pure decision, unit-tested: a capable node wins; otherwise it depends on whether any phone is connected. */
        fun classify(connectedNodes: Int, capableNodes: Int): CompanionStatus = when {
            capableNodes > 0 -> INSTALLED
            connectedNodes == 0 -> NO_PHONE
            else -> NOT_INSTALLED
        }
    }
}

/**
 * Finds out whether the companion phone app is installed and, when it isn't, opens its Play Store
 * listing on the phone. Local Data Layer queries only: nothing is sent to the companion itself.
 */
class CompanionInstall(private val context: Context) {

    /**
     * Never throws (except cancellation). Uses FILTER_ALL so a companion on a phone that is
     * momentarily out of reach still counts as installed: enrollment then reports the phone as
     * unreachable, which is the truth.
     */
    suspend fun status(): CompanionStatus = runCatching {
        withTimeoutOrNull(QUERY_TIMEOUT_MS) {
            val connected = Wearable.getNodeClient(context).connectedNodes.await()
            val capable = Wearable.getCapabilityClient(context)
                .getCapability(EnrollmentContract.CAP_PHONE, CapabilityClient.FILTER_ALL).await()
            CompanionStatus.classify(connected.size, capable.nodes.size)
                .also { logi("companion status=$it connected=${connected.size} capable=${capable.nodes.size}") }
        } ?: CompanionStatus.UNKNOWN.also { logw("companion status query timed out") }
    }.onFailure { if (it is CancellationException) throw it; logw("companion status query failed", it) }
        .getOrDefault(CompanionStatus.UNKNOWN)

    /**
     * Opens the companion's Play Store listing on the connected phone (nearby first). True if the
     * phone accepted the request. Fails on phones without the Play Store (e.g. an iPhone).
     */
    suspend fun openPlayStoreOnPhone(): Boolean = runCatching {
        withTimeoutOrNull(OPEN_TIMEOUT_MS) { open() } ?: false.also { logw("openPlayStoreOnPhone timed out") }
    }.onFailure { if (it is CancellationException) throw it; logw("openPlayStoreOnPhone failed", it) }
        .getOrDefault(false)

    private suspend fun open(): Boolean {
        val nodes = Wearable.getNodeClient(context).connectedNodes.await()
        val node = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull()
        if (node == null) {
            logw("openPlayStoreOnPhone: no connected phone")
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .setData(Uri.parse(PLAY_STORE_URI))
        val helper = RemoteActivityHelper(context, DIRECT)
        val future = helper.startRemoteActivity(intent, node.id)
        // The future completes once the phone has the request; get() rethrows its failure.
        val ok = suspendCancellableCoroutine { cont ->
            future.addListener({ cont.resume(runCatching { future.get() }.isSuccess) }, DIRECT)
            cont.invokeOnCancellation { future.cancel(false) }
        }
        logi("openPlayStoreOnPhone: node=${node.id} ok=$ok")
        return ok
    }

    private companion object {
        /** The companion shares the watch app's applicationId (one Play listing), so this is its page. */
        const val PLAY_STORE_URI = "market://details?id=org.fivesevenfive.wearvian"
        const val QUERY_TIMEOUT_MS = 5_000L
        const val OPEN_TIMEOUT_MS = 15_000L
        val DIRECT = Executor { it.run() }
    }
}
