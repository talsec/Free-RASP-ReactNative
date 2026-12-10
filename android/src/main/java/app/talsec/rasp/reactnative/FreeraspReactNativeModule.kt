package app.talsec.rasp.reactnative

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import app.talsec.rasp.security.api.ExternalIdResult
import app.talsec.rasp.security.api.PackedDataResult
import app.talsec.rasp.security.api.SuspiciousAppInfo
import app.talsec.rasp.security.api.Talsec
import app.talsec.rasp.security.api.TalsecConfig
import app.talsec.rasp.security.api.TalsecMode
import app.talsec.rasp.security.api.ThreatListener.CallState
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.UiThreadUtil.runOnUiThread
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.DeviceEventManagerModule
import app.talsec.rasp.reactnative.dispatchers.ExecutionStateDispatcher
import app.talsec.rasp.reactnative.dispatchers.ThreatDispatcher
import app.talsec.rasp.reactnative.events.RaspExecutionStateEvent
import app.talsec.rasp.reactnative.events.ThreatEvent
import app.talsec.rasp.reactnative.interfaces.PluginExecutionStateListener
import app.talsec.rasp.reactnative.interfaces.PluginThreatListener
import app.talsec.rasp.reactnative.utils.Utils
import app.talsec.rasp.reactnative.utils.getArraySafe
import app.talsec.rasp.reactnative.utils.getBooleanSafe
import app.talsec.rasp.reactnative.utils.getMapThrowing
import app.talsec.rasp.reactnative.utils.getNestedArraySafe
import app.talsec.rasp.reactnative.utils.getStringThrowing
import app.talsec.rasp.reactnative.utils.toEncodedWritableArray
import app.talsec.rasp.reactnative.utils.toSuspiciousAppDetectionConfig
import java.lang.ref.WeakReference
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

class FreeraspReactNativeModule(private val reactContext: ReactApplicationContext) :
  ReactContextBaseJavaModule(reactContext) {

  private class PendingActivityAction(val promise: Promise, val action: (Activity) -> Unit)

  // Calls that arrived before an activity was attached, accessed only on the UI thread
  private val pendingActivityActions = mutableListOf<PendingActivityAction>()

  private val lifecycleListener = object : LifecycleEventListener {
    override fun onHostResume() {
      reactContext.currentActivity?.let { runPendingActivityActions(it) }
      ThreatDispatcher.onResume()
      ExecutionStateDispatcher.onResume()
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        reactContext.currentActivity?.let { ScreenProtector.register(it) }
      }
    }

    override fun onHostPause() {
      ThreatDispatcher.onPause()
      ExecutionStateDispatcher.onPause()
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        reactContext.currentActivity?.let { ScreenProtector.unregister(it) }
      }
      if (reactContext.currentActivity?.isFinishing == true) {
        stopOngoingCallDetectionInternal()
        ThreatDispatcher.unregisterListener()
        ExecutionStateDispatcher.unregisterListener()
        PluginThreatHandler.unregisterSDKListener(reactContext)
      }
    }

    override fun onHostDestroy() {
      // Nothing to release: backgroundExecutor lives as long as the process
    }
  }

  /**
   * Runs [action] with the current activity on the UI thread. React Native attaches the activity
   * in onResume, but the JS app starts rendering in onCreate, so a call from a mount effect can
   * arrive before any activity is attached. Such a call waits for the next onHostResume, which
   * still runs before the window shows its first frame.
   */
  private fun withActivity(promise: Promise, action: (Activity) -> Unit) {
    runOnUiThread {
      val activity = reactContext.currentActivity
      if (activity != null) {
        action(activity)
      } else {
        pendingActivityActions.add(PendingActivityAction(promise, action))
      }
    }
  }

  private fun runPendingActivityActions(activity: Activity) {
    while (pendingActivityActions.isNotEmpty()) {
      pendingActivityActions.removeAt(0).action(activity)
    }
  }

  override fun invalidate() {
    runOnUiThread {
      pendingActivityActions.forEach {
        it.promise.reject(
          "NativePluginError", "React context invalidated before an activity was attached."
        )
      }
      pendingActivityActions.clear()
    }
    super.invalidate()
  }

  override fun getName(): String {
    return NAME
  }

  override fun initialize() {
    reactContext.addLifecycleEventListener(lifecycleListener)
    initializeEventKeys()
    super.initialize()
  }

  @ReactMethod
  fun talsecStart(
    options: ReadableMap, promise: Promise
  ) {
    if (talsecStarted) {
      promise.resolve("freeRASP started")
      return
    }

    try {
      val config = buildTalsecConfig(options)
      PluginThreatHandler.registerSDKListener(reactContext)
      runOnUiThread {
        Talsec.start(reactContext, config, TalsecMode.BACKGROUND)
        mainHandler.post {
          talsecStarted = true
          // This code must be called only AFTER Talsec.start
          reactContext.currentActivity?.let { activity ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
              ScreenProtector.register(activity)
            }
          }
          promise.resolve("freeRASP started")
        }
      }

    } catch (e: Exception) {
      promise.reject("TalsecInitializationError", e.message, e)
    }
  }

  // Trigger lazy initialization of the freeRASP events
  private fun initializeEventKeys() {
    ThreatEvent.ALL_EVENT_IDENTIFIERS
    RaspExecutionStateEvent.ALL_EVENT_IDENTIFIERS
  }

  /**
   * Method to get the random identifiers of callbacks
   */
  @ReactMethod
  fun getThreatIdentifiers(promise: Promise) {
    promise.resolve(
      Arguments.fromList(ThreatEvent.ALL_EVENT_IDENTIFIERS)
    )
  }

  /**
   * Method to get the random identifiers of callbacks
   */
  @ReactMethod
  fun getRaspExecutionStateIdentifiers(promise: Promise) {
    promise.resolve(
      Arguments.fromList(RaspExecutionStateEvent.ALL_EVENT_IDENTIFIERS)
    )
  }

  /**
   * Method to setup the threat message passing between native and React Native
   * @return list of [THREAT_CHANNEL_NAME, THREAT_CHANNEL_KEY, MALWARE_CHANNEL_KEY, CALL_STATE_CHANNEL_KEY]
   */
  @ReactMethod
  fun getThreatChannelData(promise: Promise) {
    val channelData: WritableArray = Arguments.createArray()
    channelData.pushString(ThreatEvent.CHANNEL_NAME)
    channelData.pushString(ThreatEvent.CHANNEL_KEY)
    channelData.pushString(ThreatEvent.MALWARE_CHANNEL_KEY)
    channelData.pushString(ThreatEvent.CALL_STATE_CHANNEL_KEY)
    promise.resolve(channelData)
  }

  /**
   * Method to setup the execution state message passing between native and React Native
   * @return list of [THREAT_CHANNEL_NAME, THREAT_CHANNEL_KEY]
   */
  @ReactMethod
  fun getRaspExecutionStateChannelData(promise: Promise) {
    val channelData: WritableArray = Arguments.createArray()
    channelData.pushString(RaspExecutionStateEvent.CHANNEL_NAME)
    channelData.pushString(RaspExecutionStateEvent.CHANNEL_KEY)
    promise.resolve(channelData)
  }

  /**
   * We never send an invalid callback over our channel.
   * Therefore, if this happens, we want to kill the app.
   */
  @ReactMethod
  fun onInvalidCallback() {
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  @ReactMethod
  fun addListener(eventName: String) {
    if (eventName == ThreatEvent.CHANNEL_NAME) {
      ThreatDispatcher.registerListener(PluginListener(reactContext))
    }
    if (eventName == RaspExecutionStateEvent.CHANNEL_NAME) {
      ExecutionStateDispatcher.registerListener(PluginListener(reactContext))
    }
  }

  @ReactMethod
  fun removeListeners(@Suppress("UNUSED_PARAMETER") count: Int) {
    // built-in RN method, however it does not suit us as it just tells
    // number of un-registered listeners, so we use `removeListenerForEvent`
  }

  @ReactMethod
  fun removeListenerForEvent(eventName: String, promise: Promise) {
    if (eventName == ThreatEvent.CHANNEL_NAME) {
      ThreatDispatcher.unregisterListener()
    }
    if (eventName == RaspExecutionStateEvent.CHANNEL_NAME) {
      ExecutionStateDispatcher.unregisterListener()
    }
    promise.resolve("Listener unregistered")
  }

  /**
   * Method to add apps to Malware whitelist, so they don't get flagged as malware
   */
  @ReactMethod
  fun addToWhitelist(packageName: String, promise: Promise) {
    Talsec.addToWhitelist(reactContext, packageName)
    promise.resolve(true)
  }

  /**
   * Method retrieves app icon for the given parameter
   * @param packageName package name of the app we want to retrieve icon for
   * @return PNG with app icon encoded as a base64 string
   */
  @ReactMethod
  fun getAppIcon(packageName: String, promise: Promise) {
    // Perform the app icon encoding on a background thread; a Promise can be settled from any thread
    backgroundExecutor.execute {
      try {
        promise.resolve(Utils.getAppIconAsBase64String(reactContext, packageName))
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in getAppIcon: ${e.message}")
      }
    }
  }

  /**
   * Method Block/Unblock screen capture
   * @param enable boolean for whether want to block or unblock the screen capture
   */
  @ReactMethod
  fun blockScreenCapture(enable: Boolean, promise: Promise) {
    withActivity(promise) { activity ->
      try {
        Talsec.blockScreenCapture(activity, enable)
        promise.resolve("Screen capture is now ${if (enable) "Blocked" else "Enabled"}.")
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in blockScreenCapture: ${e.message}")
      }
    }
  }

  /**
   * Method Returns whether screen capture is blocked or not
   * @return boolean for is screem capture blocked or not
   */
  @ReactMethod
  fun isScreenCaptureBlocked(promise: Promise) {
    withActivity(promise) { activity ->
      try {
        val isBlocked = Talsec.isScreenCaptureBlocked(activity)
        promise.resolve(isBlocked)
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in isScreenCaptureBlocked: ${e.message}")
      }
    }
  }

  /**
   * Method Block/Unblock accessibility services from reading or controlling the screen
   * @param enable boolean for whether want to block or unblock the screen control
   */
  @ReactMethod
  fun blockScreenControl(enable: Boolean, promise: Promise) {
    withActivity(promise) { activity ->
      try {
        Talsec.blockScreenControl(activity, enable)
        promise.resolve("Screen control is now ${if (enable) "Blocked" else "Enabled"}.")
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in blockScreenControl: ${e.message}")
      }
    }
  }

  /**
   * Method Returns whether screen control is blocked or not
   * @return boolean for is screen control blocked or not
   */
  @ReactMethod
  fun isScreenControlBlocked(promise: Promise) {
    withActivity(promise) { activity ->
      try {
        promise.resolve(Talsec.isScreenControlBlocked(activity))
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in isScreenControlBlocked: ${e.message}")
      }
    }
  }

  /**
   * Method Hide/Show overlay windows of other apps over the activity.
   * Requires Android 12+ and the HIDE_OVERLAY_WINDOWS permission.
   * @param enable boolean for whether want to hide or show overlay windows
   * @return boolean whether the request was applied
   */
  // Missing permission is suppressed because the decision to use the overlay API is made
  // by developer, and not enforced by the library.
  @SuppressLint("MissingPermission")
  @ReactMethod
  fun blockOverlayWindows(enable: Boolean, promise: Promise) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      promise.resolve(false)
      return
    }

    withActivity(promise) { activity ->
      try {
        promise.resolve(Talsec.blockOverlayWindows(activity, enable))
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in blockOverlayWindows: ${e.message}")
      }
    }
  }

  /**
   * Method Returns whether overlay windows of other apps are hidden or not
   * @return boolean for are overlay windows hidden or not
   */
  @ReactMethod
  fun isOverlayWindowsBlocked(promise: Promise) {
    withActivity(promise) { activity ->
      try {
        promise.resolve(Talsec.isOverlayWindowsBlocked(activity))
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in isOverlayWindowsBlocked: ${e.message}")
      }
    }
  }

  /**
   * Method starts the ongoing call (cellular and VoIP) detection for the current activity
   */
  @ReactMethod
  fun startOngoingCallDetection(promise: Promise) {
    withActivity(promise) { activity ->
      try {
        if (ongoingCallActivity?.get() !== activity) {
          stopOngoingCallDetectionInternal()
          Talsec.startOngoingCallDetection(activity)
          ongoingCallActivity = WeakReference(activity)
        }
        promise.resolve("Ongoing call detection started.")
      } catch (e: Exception) {
        promise.reject("NativePluginError", "Error in startOngoingCallDetection: ${e.message}")
      }
    }
  }

  /**
   * Method stops the ongoing call detection
   */
  @ReactMethod
  fun stopOngoingCallDetection(promise: Promise) {
    try {
      stopOngoingCallDetectionInternal()
      promise.resolve("Ongoing call detection stopped.")
    } catch (e: Exception) {
      promise.reject("NativePluginError", "Error in stopOngoingCallDetection: ${e.message}")
    }
  }

  private fun stopOngoingCallDetectionInternal() {
    ongoingCallActivity?.get()?.let { Talsec.stopOngoingCallDetection(it) }
    ongoingCallActivity = null
  }

  @ReactMethod
  fun storeExternalId(
    externalId: String, promise: Promise
  ) {
    try {
      when (val result = Talsec.storeExternalId(reactContext, externalId)) {
        is ExternalIdResult.Error -> {
          promise.reject(
            "ExternalIdError",
            "Setting up External ID failed - ${result.errorMsg}"
          )
        }

        is ExternalIdResult.Success -> {
          promise.resolve("OK - Store external ID")
          return
        }
      }
    } catch (e: Exception) {
      promise.reject(
        "NativePluginError",
        "Error during storeExternalId operation in Talsec Native Plugin"
      )
    }
  }

  @ReactMethod
  fun removeExternalId(promise: Promise) {
    try {
      Talsec.removeExternalId(reactContext)
      promise.resolve("OK - External ID removed")
    } catch (e: Exception) {
      promise.reject(
        "NativePluginError",
        "Error during storeExternalId operation in Talsec Native Plugin"
      )
    }
  }

  /**
   * Method decrypts data protected by a key bound to the app. It does not need a context and can be
   * called before [talsecStart].
   * @param data base64-encoded encrypted data
   * @return base64-encoded decrypted data
   */
  @ReactMethod
  fun decryptPackedData(data: String, promise: Promise) {
    val encrypted = try {
      Base64.decode(data, Base64.DEFAULT)
    } catch (e: IllegalArgumentException) {
      promise.reject("PackedDataError", "Packed data is not a valid base64 string")
      return
    }

    try {
      when (val result = Talsec.decryptPackedData(encrypted)) {
        is PackedDataResult.Success -> {
          promise.resolve(Base64.encodeToString(result.data, Base64.NO_WRAP))
        }

        is PackedDataResult.Error -> {
          promise.reject("PackedDataError", result.errorMsg)
        }
      }
    } catch (e: Exception) {
      promise.reject(
        "NativePluginError",
        "Error during decryptPackedData operation in Talsec Native Plugin"
      )
    }
  }

  private fun buildTalsecConfig(config: ReadableMap): TalsecConfig {
    val androidConfig = config.getMapThrowing("androidConfig")
    val packageName = androidConfig.getStringThrowing("packageName")
    val certificateHashes = androidConfig.getArraySafe("certificateHashes")

    val talsecBuilder = TalsecConfig.Builder(packageName, certificateHashes)
      .watcherMail(config.getString("watcherMail"))
      .prod(config.getBooleanSafe("isProd"))
      .killOnBypass(config.getBooleanSafe("killOnBypass", false))
      .supportedAlternativeStores(androidConfig.getArraySafe("supportedAlternativeStores"))

    if (androidConfig.hasKey("suspiciousAppDetectionConfig")) {
      val suspiciousAppConfig = androidConfig.getMapThrowing("suspiciousAppDetectionConfig")
      talsecBuilder.suspiciousAppDetection(suspiciousAppConfig.toSuspiciousAppDetectionConfig())
    }

    return talsecBuilder.build()
  }

  companion object {
    const val NAME = "FreeraspReactNative"

    /**
     * Encodes app icons and malware detections. The executor lives as long as the process and is
     * never shut down, because the activity (and the React context) can be recreated in the same
     * process. Idle threads end after 60 seconds; they are daemon threads.
     */
    private val backgroundExecutor: ExecutorService = Executors.newCachedThreadPool(object : ThreadFactory {
      private val count = AtomicInteger()

      override fun newThread(runnable: Runnable): Thread =
        Thread(runnable, "TalsecPlugin-${count.incrementAndGet()}").apply { isDaemon = true }
    })
    private val mainHandler = Handler(Looper.getMainLooper())

    internal var talsecStarted = false

    // Ongoing call detection is registered per activity
    private var ongoingCallActivity: WeakReference<Activity>? = null
  }

  internal class PluginListener(private val reactContext: ReactApplicationContext) :
    PluginThreatListener, PluginExecutionStateListener {

    override fun threatDetected(threatEventType: ThreatEvent) {
      val params = Arguments.createMap()
      params.putInt(threatEventType.channelKey, threatEventType.value)
      notifyEvent(ThreatEvent.CHANNEL_NAME, params)
    }

    override fun malwareDetected(suspiciousApps: MutableList<SuspiciousAppInfo>) {
      backgroundExecutor.execute {
        val encodedSuspiciousApps = suspiciousApps.toEncodedWritableArray(reactContext)
        mainHandler.post {
          val params = Arguments.createMap()
          params.putInt(ThreatEvent.CHANNEL_KEY, ThreatEvent.Malware.value)
          params.putArray(
            ThreatEvent.MALWARE_CHANNEL_KEY, encodedSuspiciousApps
          )
          notifyEvent(ThreatEvent.CHANNEL_NAME, params)
        }
      }
    }

    override fun ongoingCallDetected(state: CallState) {
      val params = Arguments.createMap()
      params.putInt(ThreatEvent.CHANNEL_KEY, ThreatEvent.OngoingCall.value)
      params.putString(ThreatEvent.CALL_STATE_CHANNEL_KEY, state.name)
      notifyEvent(ThreatEvent.CHANNEL_NAME, params)
    }

    override fun raspExecutionStateChanged(event: RaspExecutionStateEvent) {
      val params = Arguments.createMap()
      params.putInt(event.channelKey, event.value)
      notifyEvent(event.channelName, params)
    }

    private fun notifyEvent(eventName: String, params: WritableMap) {
      reactContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
        .emit(eventName, params)
    }
  }
}
