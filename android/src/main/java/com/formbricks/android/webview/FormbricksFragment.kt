package com.formbricks.android.webview

import android.annotation.SuppressLint
import android.app.Activity.RESULT_OK
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.addCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.viewModels
import com.formbricks.android.R
import com.formbricks.android.databinding.FragmentFormbricksBinding
import com.formbricks.android.helper.Appearance
import com.formbricks.android.logger.Logger
import com.formbricks.android.model.error.SDKError
import com.formbricks.android.model.javascript.CardRect
import com.formbricks.android.model.javascript.FileUploadData
import com.formbricks.android.sdkcore.SurveyShowEvent
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.serialization.json.JsonObject as BridgeJsonObject

/**
 * Shows one survey: the one SDK Core asked for, with its props from [ActiveSurvey]. What the page
 * does goes back to the shell through [ActiveSurvey.report].
 *
 * A `light` or `dark` overlay is a bottom-sheet dialog: its backdrop is meant to block the host
 * app, and a dialog window blocks everything. `overlay: none` cannot work that way — a dialog is a
 * window of its own and takes every touch inside its bounds, however transparent — so that case is
 * the same fragment without a dialog, with its view placed into the host Activity's content and
 * wrapped in [SurveyPassthroughLayout].
 */
internal class FormbricksFragment : BottomSheetDialogFragment() {
    private lateinit var binding: FragmentFormbricksBinding
    private lateinit var showId: String

    /** Null when this show is no longer on screen, such as a fragment restored after process death. */
    private var props: BridgeJsonObject? = null
    private val viewModel: FormbricksViewModel by viewModels()
    private var isDismissing = false

    private val isPassthrough: Boolean by lazy { arguments?.getBoolean(ARG_PASSTHROUGH) ?: false }

    /** Only set on the no-overlay path. */
    private var passthroughLayout: SurveyPassthroughLayout? = null

    /** What the open survey currently shows ("light" / "dark"), so only a real change is sent. */
    private var appliedAppearance = "light"

    /** Until the survey has rendered there is no `formbricksSurveys.setAppearance` to call. */
    private var surveyRendered = false
    private val appearanceListener: () -> Unit = {
        // The host may call setAppearance from any thread; the WebView is main-thread only.
        Handler(Looper.getMainLooper()).post { syncAppearance() }
    }

    /** Set once this show has reported its end, so it ends exactly once. */
    private var endReported = false

    private fun report(event: SurveyShowEvent) {
        if (event is SurveyShowEvent.Closed || event is SurveyShowEvent.Failed) {
            if (endReported) return
            endReported = true
        }
        ActiveSurvey.report(showId, event)
    }

    private var webAppInterface = WebAppInterface(object : WebAppInterface.WebAppCallback {
        // JavaScript interface calls arrive on a WebView background thread; [report] and the
        // fragment's own state are touched on the main thread only.
        override fun onClose() {
            Handler(Looper.getMainLooper()).post {
                report(SurveyShowEvent.Closed)
                safeDismiss()
            }
        }

        override fun onDisplayCreated() {
            Handler(Looper.getMainLooper()).post { report(SurveyShowEvent.DisplayCreated) }
        }

        override fun onResponseCreated(responseId: String?) {
            Handler(Looper.getMainLooper()).post {
                report(SurveyShowEvent.ResponseCreated(responseId))
            }
        }

        /**
         * Fires when the survey is completed and the finished response has been accepted by
         * the backend. The sheet is still dismissed by [onClose].
         */
        override fun onFinished(responseId: String?) {
            Handler(Looper.getMainLooper()).post { report(SurveyShowEvent.Finished(responseId)) }
        }

        override fun onFilePick(data: FileUploadData) {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, data.fileUploadParams.allowedExtensionsArray())
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, data.fileUploadParams.allowMultipleFiles)

            resultLauncher.launch(intent)
        }

        override fun onSurveyLibraryLoadError() {
            val error = SDKError.unableToLoadFormbicksJs
            Logger.e(error)
            Handler(Looper.getMainLooper()).post {
                report(SurveyShowEvent.Failed("the survey renderer could not load"))
                safeDismiss()
            }
        }

        override fun onSurveyRendered() {
            // JavaScript interface calls arrive on a WebView background thread.
            Handler(Looper.getMainLooper()).post {
                surveyRendered = true
                syncAppearance() // sends only if the value changed while loading
            }
        }

        override fun onCardRectChange(rect: CardRect?) {
            // JavaScript interface calls arrive on a WebView background thread.
            Handler(Looper.getMainLooper()).post {
                val layout = passthroughLayout ?: return@post
                // CSS pixels to physical pixels: the viewport is pinned at initial-scale=1.0.
                layout.touchRegion =
                    SurveyTouchRegion.forReported(rect, layout.resources.displayMetrics.density)
            }
        }
    })

    public var resultLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val intent: Intent? = result.data
                var uriArray: MutableList<Uri> = mutableListOf()

                val dataString = intent?.dataString
                if (null != dataString) {
                    uriArray = arrayOf(dataString.toUri()).toMutableList()
                } else {
                    val clipData = intent?.clipData
                    if (null != clipData) {
                        for (i in 0 until clipData.itemCount) {
                            val uri = clipData.getItemAt(i).uri
                            uriArray.add(uri)
                        }
                    }
                }

                val jsonArray = com.google.gson.JsonArray()
                uriArray.forEach { uri ->
                    val type = activity?.contentResolver?.getType(uri)
                    val fileName = getFileName(uri)
                    val base64 = "data:$type;base64,${uriToBase64(uri)}"
                    val json = JsonObject()
                    json.addProperty("name", fileName)
                    json.addProperty("type", type)
                    json.addProperty("base64", base64)
                    jsonArray.add(json)
                }
                binding.formbricksWebview.evaluateJavascript(
                    """window.formbricksSurveys.onFilePick($jsonArray)"""
                ) { result ->
                    print(result)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showId = arguments?.getString(ARG_SHOW_ID).orEmpty()
        props = ActiveSurvey.attach(showId, this)
        // Has to happen here: DialogFragment decides whether to build a dialog right after
        // onCreate, and a fragment added without a container would otherwise get one.
        if (isPassthrough) showsDialog = false
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = FragmentFormbricksBinding.inflate(inflater).apply {
            lifecycleOwner = viewLifecycleOwner
        }
        binding.viewModel = viewModel

        if (!isPassthrough) return binding.root
        return SurveyPassthroughLayout(requireContext()).also {
            it.addView(
                binding.root,
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            passthroughLayout = it
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        setStyle(STYLE_NO_FRAME, R.style.BottomSheetDialog)
        return super.onCreateDialog(savedInstanceState)
    }

    @Suppress("DEPRECATION")
    override fun onStart() {
        super.onStart()
        // The bottom-sheet setup below needs the dialog, which the no-overlay path does not have.
        if (isPassthrough) return
        val view: FrameLayout = dialog?.findViewById(
            com.google.android.material.R.id.design_bottom_sheet
        )!!
        view.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
        val behavior = BottomSheetBehavior.from(view)
        behavior.peekHeight = resources.displayMetrics.heightPixels
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.isFitToContents = false
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED)

        dialog?.setCancelable(false)

        dialog?.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val surveyProps = props
        if (surveyProps == null) {
            // Restored after the process died: the show it belonged to is gone.
            safeDismiss()
            return
        }
        if (isPassthrough) attachToHostContent(view)
        dialog?.window?.setDimAmount(0.0f)
        binding.formbricksWebview.setBackgroundColor(Color.TRANSPARENT)
        binding.formbricksWebview.let {
            // First configure the WebView
            it.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
            }

            it.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    consoleMessage?.let { cm ->
                        val log = "[CONSOLE:${cm.messageLevel()}] \"${cm.message()}\", " +
                            "source: ${cm.sourceId()} (${cm.lineNumber()})"
                        Logger.d(log)
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }

            it.webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    Logger.d("WebView Error: ${error?.description}")
                }

                /**
                 * The app's WebViews share one renderer, and returning false here lets Android
                 * kill the app with it. The survey can't go on without its page: drop the dead
                 * WebView and end the show as failed. (Android only calls this from API 26.)
                 */
                @RequiresApi(Build.VERSION_CODES.O)
                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail
                ): Boolean {
                    val reason = if (detail.didCrash()) "crashed" else "was killed to free memory"
                    surveyRendered = false
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                    report(SurveyShowEvent.Failed("the survey's WebView renderer $reason"))
                    safeDismiss()
                    return true
                }
            }

            it.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    dialog?.window?.setSoftInputMode(
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    )
                }
            }

            // Stop the WebView from darkening the survey itself: it renders its own dark theme.
            // API 33+ darkens algorithmically only when asked, 29-32 through force dark.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                it.settings.isAlgorithmicDarkeningAllowed = false
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                it.settings.forceDark = WebSettings.FORCE_DARK_OFF
            }

            it.setInitialScale(1)
            it.addJavascriptInterface(webAppInterface, WebAppInterface.INTERFACE_NAME)
            surveyRendered = false
            // Before resolving, so no change slips between.
            Appearance.addListener(appearanceListener)
            appliedAppearance = Appearance.resolve(requireActivity())
            viewModel.loadHtml(surveyProps, appliedAppearance)
        }
    }

    /**
     * Puts the survey on top of the host Activity's content.
     *
     * The fragment is added without a container, so the FragmentManager creates the view but
     * places it nowhere. Placing it by hand, rather than adding the fragment into
     * `android.R.id.content`, keeps this working when the host handed us a child FragmentManager,
     * whose container lookup would not find that id and would crash the commit.
     */
    private fun attachToHostContent(view: View) {
        val content = requireActivity().findViewById<ViewGroup>(android.R.id.content)
        content.addView(
            view,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // The dialog swallowed back (it is not cancelable). Here back would otherwise reach the
        // host, which may navigate away and leave the survey floating over another screen, so it
        // closes the survey instead.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { safeDismiss() }
    }

    /** Sends the resolved appearance into the open survey, only when it actually changed. */
    private fun syncAppearance() {
        val activity = activity ?: return
        if (!surveyRendered || !isAdded || view == null) return // hold until the renderer exists
        val resolved = Appearance.resolve(activity)
        if (resolved == appliedAppearance) return
        appliedAppearance = resolved
        binding.formbricksWebview.evaluateJavascript(Appearance.switchScript(resolved), null)
    }

    /** The app's night mode changed without recreating the Activity, which keeps the answers. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncAppearance()
    }

    override fun onDestroyView() {
        Appearance.removeListener(appearanceListener)
        // The FragmentManager only removes views it placed itself; this one it did not.
        (view?.parent as? ViewGroup)?.removeView(view)
        passthroughLayout = null
        super.onDestroyView()
    }

    private fun getFileName(uri: Uri): String? {
        var fileName: String? = null
        activity?.contentResolver?.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1 && cursor.moveToFirst()) {
                fileName = cursor.getString(nameIndex)
            }
        }
        return fileName
    }

    private fun uriToBase64(uri: Uri): String? = try {
        val inputStream: InputStream? = activity?.contentResolver?.openInputStream(uri)
        val outputStream = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var bytesRead: Int

        while (inputStream?.read(buffer).also { bytesRead = it ?: -1 } != -1) {
            outputStream.write(buffer, 0, bytesRead)
        }

        inputStream?.close()
        outputStream.close()

        Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
    } catch (e: Exception) {
        Logger.w("Could not read the picked file: ${e.message}")
        null
    }

    /**
     * Dismisses only the survey, whatever state the host is in.
     *
     * Once the host has saved its state (it is in the background) a plain `dismiss()` throws, so
     * this allows state loss: the survey is over, there is nothing to restore. Finishing the host to
     * get around it would restart the user's app, so the host Activity is never touched here.
     */
    internal fun safeDismiss() {
        if (isDismissing) return
        isDismissing = true

        try {
            if (isAdded) dismissAllowingStateLoss()
        } catch (e: Exception) {
            val error = SDKError.somethingWentWrongError
            Logger.e(error)
        }
    }

    override fun onDestroy() {
        // Gone for good (closed, or its Activity finished), not just recreated: the show is over.
        // A close the page already reported makes this a no-op.
        if (activity?.isChangingConfigurations != true) {
            report(SurveyShowEvent.Closed)
            ActiveSurvey.detach(this)
        }
        super.onDestroy()
        isDismissing = false
    }

    public companion object {
        private val TAG: String by lazy { FormbricksFragment::class.java.simpleName }
        private const val ARG_SHOW_ID = "show_id"
        private const val ARG_PASSTHROUGH = "passthrough"

        /**
         * Shows the survey of [showId], whose props are in [ActiveSurvey]. SDK Core alone decides
         * that one survey shows at a time, so nothing here checks for another.
         */
        public fun show(
            childFragmentManager: FragmentManager,
            showId: String,
            overlay: SurveyOverlay
        ) {
            val passthrough = overlay == SurveyOverlay.NONE

            val fragment = FormbricksFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SHOW_ID, showId)
                    putBoolean(ARG_PASSTHROUGH, passthrough)
                }
            }
            if (passthrough) {
                // No container: the fragment places its own view (see attachToHostContent).
                childFragmentManager.beginTransaction().add(fragment, TAG).commitNow()
            } else {
                fragment.showNow(childFragmentManager, TAG)
            }
        }
    }
}
