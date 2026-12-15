package dev.albizia.jackfield

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import dev.albizia.jackfield.store.CallEntity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap

/** Core-Telecom sessions plus the mandatory CallStyle notification, with explicit fallback. */
internal class TelecomPresentation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val controls: MutableMap<String, CallControlScope> = ConcurrentHashMap(),
) : CallPresentation {
    private val notifications = CallNotifications(context)
    private val waitingForAnswer = ConcurrentHashMap.newKeySet<String>()
    private var manager: CallsManager? = null
    @Volatile private var fallback = false
    lateinit var controller: CallController
    var answer: suspend (String) -> Boolean = { false }
    init {
        if (ownCallsPermission()) try {
            manager = CallsManager(context).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_SUPPORTS_VIDEO_CALLING) }
        } catch (_: Exception) { fallback = true }
    }
    private fun ownCallsPermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.MANAGE_OWN_CALLS) == PackageManager.PERMISSION_GRANTED
    override val mechanism: String get() = when {
        manager != null && !fallback && ownCallsPermission() -> "nativeCallUi"
        notifications.permitted() -> "systemNotification"
        else -> "unavailable"
    }
    override fun permissions() = mapOf("manageOwnCalls" to if (ownCallsPermission()) "granted" else "denied", "notifications" to if (notifications.permitted()) "granted" else "denied")

    override suspend fun show(call: CallEntity, incoming: Boolean) {
        val telecom = manager
        if (telecom != null && !fallback && ownCallsPermission()) {
            val registered = CompletableDeferred<Boolean>()
            val job = scope.launch {
                var added = false
                try {
                    telecom.addCall(
                        CallAttributesCompat(call.callerName, Uri.fromParts("sip", call.callerId, null),
                            if (incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
                            if (call.media == "video") CallAttributesCompat.CALL_TYPE_VIDEO_CALL else CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                            callCapabilities = 0),
                        onAnswer = {
                            Log.i(TAG, "stage=telecom.answer callId=${call.callId}")
                            waitingForAnswer.add(call.callId)
                            try {
                                val accepted = answer(call.callId)
                                Log.i(TAG, "stage=telecom.answer_result callId=${call.callId} accepted=$accepted")
                                if (!accepted) throw JackfieldFailure("temporarilyUnavailable")
                            }
                            finally { waitingForAnswer.remove(call.callId) }
                        },
                        onDisconnect = { cause ->
                            val reason = if (cause.code == DisconnectCause.REJECTED) "rejected" else "local"
                            Log.i(TAG, "stage=telecom.disconnect callId=${call.callId} code=${cause.code} reason=$reason")
                            controls.remove(call.callId)
                            controller.endCall(call.callId, reason)
                        },
                        // v1 has no hold/mute events. Never acknowledge a media change the host cannot observe.
                        onSetActive = { if (controller.snapshot(call.callId)?.state != "active") throw JackfieldFailure("unsupported") },
                        onSetInactive = { throw JackfieldFailure("unsupported") },
                    ) {
                        controls[call.callId] = this
                        added = true
                        notifications.show(call)
                        registered.complete(true)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    registered.complete(false)
                    if (added) {
                        controls.remove(call.callId)
                        controller.recordError(failure)
                        try { controller.endCall(call.callId, "failed") } catch (error: Exception) { controller.recordError(error) }
                    }
                } finally { controls.remove(call.callId) }
            }
            if (withTimeoutOrNull(6000) { registered.await() } == true) return
            job.cancel()
            fallback = true
        }
        if (!notifications.permitted()) throw JackfieldFailure("permissionDenied")
        notifications.show(call)
    }
    override suspend fun update(call: CallEntity) { notifications.show(call) }
    override suspend fun activate(call: CallEntity) {
        if (waitingForAnswer.contains(call.callId)) return
        controls[call.callId]?.let { control ->
            val result = control.answer(if (call.media == "video") CallAttributesCompat.CALL_TYPE_VIDEO_CALL else CallAttributesCompat.CALL_TYPE_AUDIO_CALL)
            if (result !is CallControlResult.Success) throw JackfieldFailure("temporarilyUnavailable")
        }
    }
    override suspend fun setAudioRoute(callId: String, speakerOn: Boolean): String {
        val control = controls[callId] ?: throw JackfieldFailure("temporarilyUnavailable")
        val endpoint = withTimeoutOrNull(3000) {
            control.availableEndpoints.first { endpoints ->
                endpoints.any {
                    if (speakerOn) it.type == CallEndpointCompat.TYPE_SPEAKER
                    else it.type in setOf(
                        CallEndpointCompat.TYPE_BLUETOOTH,
                        CallEndpointCompat.TYPE_WIRED_HEADSET,
                        CallEndpointCompat.TYPE_EARPIECE,
                    )
                }
            }.let { endpoints ->
                val preferredTypes = if (speakerOn) {
                    listOf(CallEndpointCompat.TYPE_SPEAKER)
                } else {
                    listOf(
                        CallEndpointCompat.TYPE_BLUETOOTH,
                        CallEndpointCompat.TYPE_WIRED_HEADSET,
                        CallEndpointCompat.TYPE_EARPIECE,
                    )
                }
                preferredTypes.firstNotNullOfOrNull { type ->
                    endpoints.firstOrNull { it.type == type }
                }
            }
        } ?: throw JackfieldFailure("temporarilyUnavailable")
        val request = control.requestEndpointChange(endpoint)
        if (request !is CallControlResult.Success) {
            throw JackfieldFailure("temporarilyUnavailable")
        }
        val activeEndpoint = withTimeoutOrNull(3000) {
            control.currentCallEndpoint.first { it.identifier == endpoint.identifier }
        } ?: throw JackfieldFailure("temporarilyUnavailable")
        Log.i(
            "JackfieldCallFlow",
            "stage=telecom.audio_route callId=$callId requestedSpeaker=$speakerOn " +
                "activeType=${activeEndpoint.type} endpoint=${activeEndpoint.name}",
        )
        return activeEndpoint.name.toString()
    }

    override suspend fun end(callId: String) {
        Log.i(TAG, "stage=telecom.presentation_end callId=$callId hasControl=${controls.containsKey(callId)}")
        notifications.end(callId)
        controls[callId]?.let { control ->
            try {
                if (control.disconnect(DisconnectCause(DisconnectCause.LOCAL)) !is CallControlResult.Success) throw JackfieldFailure("temporarilyUnavailable")
            } finally {
                // addCall completes after either result and removes this session's control.
                controls.remove(callId, control)
            }
        }
    }

    private companion object {
        const val TAG = "JackfieldCallFlow"
    }
}
