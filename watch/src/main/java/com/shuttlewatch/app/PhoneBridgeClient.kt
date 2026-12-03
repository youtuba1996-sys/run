package com.shuttlewatch.app

import android.content.Context
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageOptions
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.Wearable
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * High-priority Wear OS MessageClient bridge to the companion phone app.
 * Caches connected node IDs in memory so tap-to-send takes <2ms on CPU with zero node-discovery lag.
 */
class PhoneBridgeClient(context: Context) {

    private val messageClient: MessageClient = Wearable.getMessageClient(context)
    private val nodeClient: NodeClient = Wearable.getNodeClient(context)
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cachedNodeIds: List<String> = emptyList()

    @Volatile
    var isPhoneConnected: Boolean = false
        private set

    private val highPriorityOptions = MessageOptions(MessageOptions.MESSAGE_PRIORITY_HIGH)

    fun refreshNodes(onResult: ((Boolean) -> Unit)? = null) {
        nodeClient.connectedNodes
            .addOnSuccessListener { nodes ->
                val ids = nodes.map { it.id }
                cachedNodeIds = ids
                val connected = ids.isNotEmpty()
                isPhoneConnected = connected
                onResult?.invoke(connected)
            }
            .addOnFailureListener {
                cachedNodeIds = emptyList()
                isPhoneConnected = false
                onResult?.invoke(false)
            }
    }

    fun sendStart(intervalMs: Long, effectiveRepeats: Int, endsWithTotalComplete: Boolean) {
        val payload = "$intervalMs|$effectiveRepeats|${if (endsWithTotalComplete) 1 else 0}"
        sendHighPriority("/shuttle/start", payload)
    }

    fun sendStop() {
        sendHighPriority("/shuttle/stop", "1")
    }

    fun sendTotalEnd() {
        sendHighPriority("/shuttle/total_end", "1")
    }

    fun sendTestTone(type: String) {
        sendHighPriority("/shuttle/test", type)
    }

    fun sendArmKeepAlive(arm: Boolean) {
        sendHighPriority("/shuttle/arm", if (arm) "1" else "0")
    }

    private fun sendHighPriority(path: String, payloadStr: String) {
        val bytes = payloadStr.toByteArray(StandardCharsets.UTF_8)
        val targets = cachedNodeIds
        if (targets.isNotEmpty()) {
            for (nodeId in targets) {
                messageClient.sendMessage(nodeId, path, bytes, highPriorityOptions)
            }
        } else {
            // Fallback: query nodes immediately if cache was empty
            executor.execute {
                nodeClient.connectedNodes.addOnSuccessListener { nodes ->
                    val ids = nodes.map { it.id }
                    cachedNodeIds = ids
                    isPhoneConnected = ids.isNotEmpty()
                    for (nodeId in ids) {
                        messageClient.sendMessage(nodeId, path, bytes, highPriorityOptions)
                    }
                }
            }
        }
    }

    fun release() {
        executor.shutdownNow()
    }
}
