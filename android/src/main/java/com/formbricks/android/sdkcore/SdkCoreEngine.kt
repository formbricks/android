package com.formbricks.android.sdkcore

/**
 * One copy of SDK Core running in a JavaScript engine. The shell only talks to this interface, so
 * everything outside the engines is the same whichever one runs (spec section 7).
 *
 * An engine is used once: [start], then any number of [send], then [close]. Every [Listener] call
 * may arrive on any thread; the shell moves them onto its own serial thread.
 */
internal interface SdkCoreEngine {
    /** For the `info` line after `ready`: which engine ran the copy. Known once started. */
    val name: String

    /**
     * Loads [code] and calls `formbricksSdkCore.createSdkCore(host)`. [Listener.onStarted] follows
     * when SDK Core is listening, or [Listener.onFailure] when it could not start.
     */
    fun start(code: String, listener: Listener)

    /** Hands one JSON message to SDK Core's `receive`, in order. Ignored before start or after close. */
    fun send(json: String)

    /** Stops SDK Core and frees the engine. Nothing reaches the listener afterwards. */
    fun close()

    interface Listener {
        /**
         * The engine is up and SDK Core's code runs next. A failure before this is the engine's
         * own; from here on it counts against the copy. Blocks until the shell has noted it.
         */
        fun onCodeWillRun()

        /** SDK Core is loaded and listening: messages sent from now on reach `receive`. */
        fun onStarted()

        /** A message SDK Core sent with `host.send`. */
        fun onMessage(json: String)

        /** `receive` or a timer callback threw. SDK Core itself keeps running. */
        fun onThrow(message: String)

        /** The copy could not start, or the engine died (a crashed sandbox or renderer). */
        fun onFailure(reason: String)
    }
}
