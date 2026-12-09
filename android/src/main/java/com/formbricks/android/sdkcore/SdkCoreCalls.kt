package com.formbricks.android.sdkcore

import kotlinx.serialization.json.JsonObject

/** How SDK Core answered a command: `command.result` with `ok`, or with an error code and message. */
internal sealed class SdkCoreCommandResult {
    object Ok : SdkCoreCommandResult()

    data class Failure(val code: String, val message: String) : SdkCoreCommandResult()

    companion object {
        const val NOT_SETUP: String = "not_setup"

        /** Not an SDK Core code: the shell dropped the call because 100 newer ones were waiting. */
        const val DROPPED: String = "dropped"
    }
}

/** One public method call on its way to SDK Core as a `command`. */
internal class SdkCoreCall(
    val id: String,
    val name: String,
    val args: JsonObject,
    private val completion: ((SdkCoreCommandResult) -> Unit)?
) {
    fun finish(result: SdkCoreCommandResult) {
        completion?.invoke(result)
    }
}

/**
 * The calls that wait for SDK Core, and those sent but not yet answered. Calls made before `ready`
 * wait here, at most [LIMIT] of them: the oldest is dropped with a warning (spec section 3), but
 * never a `setup`, since SDK Core refuses every other call until it has run.
 *
 * Not thread-safe: the shell uses it on its own thread only.
 */
internal class SdkCoreCalls(private val warn: (String) -> Unit) {
    private val waiting = ArrayDeque<SdkCoreCall>()
    private val inFlight = LinkedHashMap<String, SdkCoreCall>()

    fun wait(call: SdkCoreCall) {
        waiting.addLast(call)
        if (waiting.size <= LIMIT) return
        val dropped = waiting.firstOrNull { it.name != "setup" } ?: waiting.first()
        waiting.remove(dropped)
        warn("Dropped \"${dropped.name}\": $LIMIT calls already wait for SDK Core")
        dropped.finish(
            SdkCoreCommandResult.Failure(
                SdkCoreCommandResult.DROPPED,
                "Too many calls waited for SDK Core"
            )
        )
    }

    /** The waiting calls, oldest first, which no longer wait here. */
    fun takeWaiting(): List<SdkCoreCall> {
        val calls = waiting.toList()
        waiting.clear()
        return calls
    }

    /** Whether a [name] call waits here or was sent and not yet answered. */
    fun hasUnanswered(name: String): Boolean =
        waiting.any { it.name == name } || inFlight.values.any { it.name == name }

    /** The [names] calls sent and not yet answered, then those waiting, each oldest first. */
    fun unanswered(names: Set<String>): List<SdkCoreCall> =
        (inFlight.values + waiting).filter { it.name in names }

    fun sent(call: SdkCoreCall) {
        inFlight[call.id] = call
    }

    /** The call [id] names, which is no longer in flight; null for an id this shell never sent. */
    fun answered(id: String): SdkCoreCall? = inFlight.remove(id)

    fun failAll(code: String, message: String) {
        val calls = takeWaiting() + inFlight.values.toList()
        inFlight.clear()
        calls.forEach { it.finish(SdkCoreCommandResult.Failure(code, message)) }
    }

    companion object {
        const val LIMIT: Int = 100
    }
}
