package com.formbricks.android.sdkcore

import kotlinx.serialization.json.JsonPrimitive

/**
 * The JavaScript both engines wrap around SDK Core, and the frames that cross the engine boundary.
 *
 * Each engine has one string channel in each direction (a message port in the sandbox, a
 * `@JavascriptInterface` and `evaluateJavascript` in the WebView). The first character of a frame
 * says what it carries, the rest is the payload:
 *
 * - shell to engine: [TO_CORE] + a message for `receive`, [TIMER_FIRED] + a timer id.
 * - engine to shell: [FROM_CORE] + a message SDK Core sent, [THREW] + what `receive` or a timer
 *   threw, [TIMER_START] + `id:ms`, [TIMER_CLEAR] + id, and in the WebView [STARTED] or
 *   [FAILED] + why.
 *
 * Everything runs inside one function, so the shell's helpers never become globals (their names
 * start with `__fb` so SDK Core's own code can't hit one by accident). SDK Core's UMD file still
 * sets `globalThis.formbricksSdkCore` itself. SDK Core's code is concatenated, never re-indented.
 */
internal object SdkCoreBootstrap {
    const val TO_CORE = 'm'
    const val FROM_CORE = 'm'
    const val THREW = 'e'
    const val TIMER_START = 't'
    const val TIMER_FIRED = 't'
    const val TIMER_CLEAR = 'c'
    const val STARTED = 's'
    const val FAILED = 'f'

    /** What the WebView's script evaluates to once it ran to the end, so a parse error shows. */
    const val WEBVIEW_COMPLETION = "formbricks-sdk-core-loaded"

    /** What the sandbox's script promise resolves to once SDK Core listens on its port. */
    const val SANDBOX_COMPLETION = "formbricks-sdk-core-listening"

    /**
     * Globals a bare engine must not have (the conformance check `baseline.globals`). The isolate
     * has `console`; the rest are listed in case a later WebView adds one. `android` stays: the
     * shell reads its message port through it before SDK Core loads.
     */
    private val globalsOutsideTheBaseline = listOf(
        "console", "setInterval", "clearInterval", "setImmediate", "queueMicrotask",
        "structuredClone", "fetch", "XMLHttpRequest", "URL", "URLSearchParams", "crypto",
        "TextEncoder", "TextDecoder"
    )

    /**
     * For the JavaScriptSandbox isolate. It has no timers, so `setTimeout` and `clearTimeout` are
     * frames the shell answers. The script evaluates to a promise that resolves to
     * [SANDBOX_COMPLETION] once SDK Core is created and listening on [portName]; a throw rejects it.
     */
    fun sandboxScript(code: String, portName: String): String {
        val removals = globalsOutsideTheBaseline.joinToString(",") { quote(it) }
        val before = """
            |(function () {
            |$HELPERS
            |  [$removals].forEach(function (name) { delete globalThis[name]; });
            |  globalThis.setTimeout = function (callback, delay) {
            |    var id = String(++__fbNextTimerId);
            |    var ms = Number(delay);
            |    __fbTimers[id] = callback;
            |    __fbPost("$TIMER_START" + id + ":" + (isFinite(ms) && ms > 0 ? ms : 0));
            |    return Number(id);
            |  };
            |  globalThis.clearTimeout = function (id) {
            |    var key = String(id);
            |    if (Object.prototype.hasOwnProperty.call(__fbTimers, key)) {
            |      delete __fbTimers[key];
            |      __fbPost("$TIMER_CLEAR" + key);
            |    }
            |  };
            |  var __fbPort = android.getNamedPort(${quote(portName)});
        """.trimMargin()
        val after = """
            |  return __fbPort.then(function (port) {
            |    port.onmessage = function (event) { __fbDeliver(String(event.data)); };
            |    __fbConnect(function (frame) { port.postMessage(frame); });
            |    __fbCreateCore();
            |    return ${quote(SANDBOX_COMPLETION)};
            |  });
            |})();
        """.trimMargin()
        return before + "\n" + code + "\n;\n" + after
    }

    /**
     * For the hidden WebView, which has its own timers. [hostName] is the `@JavascriptInterface`;
     * [deliverName] is the one global the shell adds, which `evaluateJavascript` calls.
     */
    fun webViewScript(code: String, hostName: String, deliverName: String): String {
        val before = """
            |(function () {
            |$HELPERS
            |  __fbConnect(function (frame) { $hostName.post(frame); });
            |  Object.defineProperty(globalThis, ${quote(deliverName)}, { value: __fbDeliver });
        """.trimMargin()
        val after = """
            |  try {
            |    __fbCreateCore();
            |    __fbPost("$STARTED");
            |  } catch (error) {
            |    __fbPost("$FAILED" + __fbDescribe(error));
            |  }
            |  return ${quote(WEBVIEW_COMPLETION)};
            |})();
        """.trimMargin()
        return before + "\n" + code + "\n;\n" + after
    }

    /**
     * A JS string literal for [value]. U+2028/2029 are escaped too, for engines before ES2019, and
     * `<`, so a value inside an inline script can't end it with `</script>`.
     */
    fun quote(value: String): String = JsonPrimitive(value).toString()
        .replace("<", "\\u003c")
        .replace(" ", "\\u2028")
        .replace(" ", "\\u2029")

    /**
     * Shared by both scripts. `__fbPost` holds frames until the channel is connected; `__fbDeliver`
     * hands a frame from the shell to SDK Core or to a timer and reports what they throw.
     */
    private val HELPERS = """
        |  var __fbQueued = [];
        |  var __fbPostFrame = null;
        |  var __fbCore = null;
        |  var __fbTimers = {};
        |  var __fbNextTimerId = 0;
        |  function __fbPost(frame) {
        |    if (__fbPostFrame) { __fbPostFrame(frame); } else { __fbQueued.push(frame); }
        |  }
        |  function __fbConnect(postFrame) {
        |    __fbPostFrame = postFrame;
        |    var waiting = __fbQueued;
        |    __fbQueued = [];
        |    for (var i = 0; i < waiting.length; i++) { postFrame(waiting[i]); }
        |  }
        |  function __fbDescribe(error) {
        |    try { return error && error.stack ? String(error.stack) : String(error); }
        |    catch (ignored) { return "unknown error"; }
        |  }
        |  function __fbDeliver(frame) {
        |    var kind = frame.charAt(0);
        |    var body = frame.slice(1);
        |    if (kind === "$TO_CORE") {
        |      if (!__fbCore) { return; }
        |      try { __fbCore.receive(body); } catch (error) { __fbPost("$THREW" + __fbDescribe(error)); }
        |    } else if (kind === "$TIMER_FIRED") {
        |      var callback = __fbTimers[body];
        |      delete __fbTimers[body];
        |      if (typeof callback !== "function") { return; }
        |      try { callback(); } catch (error) { __fbPost("$THREW" + __fbDescribe(error)); }
        |    }
        |  }
        |  function __fbCreateCore() {
        |    var api = globalThis.formbricksSdkCore;
        |    if (!api || typeof api.createSdkCore !== "function") {
        |      throw new Error("the file does not define formbricksSdkCore.createSdkCore");
        |    }
        |    var created = api.createSdkCore({
        |      send: function (json) {
        |        // The contract sends JSON strings only; anything else is not a message.
        |        if (typeof json === "string") { __fbPost("$FROM_CORE" + json); }
        |      }
        |    });
        |    if (!created || typeof created.receive !== "function") {
        |      throw new Error("createSdkCore returned no receive function");
        |    }
        |    __fbCore = created;
        |  }
    """.trimMargin()
}
