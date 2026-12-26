package com.swordfish.libretrodroid.session

import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.MainThread
import androidx.graphics.opengl.GLRenderer
import androidx.graphics.opengl.egl.EGLManager
import com.swordfish.libretrodroid.Controller
import com.swordfish.libretrodroid.DetachedVirtualFile
import com.swordfish.libretrodroid.KtUtils.runOnUIThread
import com.swordfish.libretrodroid.LibretroDroid
import com.swordfish.libretrodroid.RumbleEvent
import com.swordfish.libretrodroid.ShaderConfig
import com.swordfish.libretrodroid.Variable
import com.swordfish.libretrodroid.ViewportAlignment
import com.swordfish.libretrodroid.toNativeShader
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.properties.Delegates

private const val LOG_TAG = "LibretroDroidSession"
private const val TEARDOWN_TIMEOUT_MS = 5_000L

object LibretroDroidSession {
    private lateinit var config: SessionConfig
    private var teardown = CountDownLatch(1)
    private val errorEvents = MutableSharedFlow<Throwable>(replay = 1)
    private val rumble = MutableSharedFlow<RumbleEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val errors = errorEvents.asSharedFlow()
    val rumbleEvents = rumble.asSharedFlow()

    private val frameEvents = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** An event after core steps; events coalesce when the collector lags, and only steps after subscribing are seen. */
    val frames = frameEvents.asSharedFlow()

    private val callbacks = LibretroDroid.NativeCallbacks { port, weak, strong ->
        rumble.tryEmit(RumbleEvent(port, weak, strong))
    }
    @Volatile private var activeRenderer: LibretroDroidRenderer? = null

    @Volatile private var failure: Throwable? = null
    @Volatile private var gameLoaded = false
    private lateinit var eglManager: EGLManager

    var audioEnabled: Boolean by Delegates.observable(true) { _, _, value ->
        send { LibretroDroid.setAudioEnabled(value) }
    }

    var frameSpeed: Int by Delegates.observable(1) { _, _, value ->
        send { LibretroDroid.setFrameSpeed(value) }
    }

    var shader: ShaderConfig by Delegates.observable(ShaderConfig.Default) { _, _, value ->
        send { LibretroDroid.setShaderConfig(value.toNativeShader()) }
    }

    var viewport: RectF by Delegates.observable(RectF(0f, 0f, 1f, 1f)) { _, _, value ->
        val rect = RectF(value)
        send { LibretroDroid.setViewport(rect.left, rect.top, rect.width(), rect.height()) }
    }

    var viewportAlignment: ViewportAlignment by Delegates.observable(ViewportAlignment.CENTER) { _, _, value ->
        send { LibretroDroid.setViewportAlignment(value.value) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @MainThread
    fun create(
        config: SessionConfig,
        initialSram: ByteArray? = null,
        initialState: InitialState? = null
    ) {
        check(activeRenderer == null) { "A session is already active" }
        this.config = config

        teardown = CountDownLatch(1)
        failure = null
        gameLoaded = false
        audioEnabled = true
        frameSpeed = 1
        shader = config.shader
        viewport = RectF(0f, 0f, 1f, 1f)
        viewportAlignment = config.viewportAlignment
        errorEvents.resetReplayCache()

        val renderer = LibretroDroidRenderer(config.glesVersion, callbacks, ::emitFrame, ::fail, ::isUsable)
        renderer.registerEGLContextCallback(object : GLRenderer.EGLContextCallback {
            override fun onEGLContextCreated(eglManager: EGLManager) {
                LibretroDroidSession.eglManager = eglManager
                try {
                    eglManager.makeCurrent(eglManager.defaultSurface)
                    initialize(eglManager, initialSram, initialState)
                } catch (error: Throwable) {
                    fail(error)
                }
            }

            override fun onEGLContextDestroyed(eglManager: EGLManager) {
                try {
                    eglManager.makeCurrent(eglManager.defaultSurface)
                    LibretroDroid.destroy()
                } catch (error: Throwable) {
                    fail(error)
                } finally {
                    teardown.countDown()
                }
            }
        })
        activeRenderer = renderer
        activeRenderer?.start()
    }

    @MainThread
    fun destroy() {
        val currentRenderer = activeRenderer ?: return
        currentRenderer.stop()
        val tornDown = teardown.await(TEARDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!tornDown) {
            Log.e(LOG_TAG, "The engine did not shut down within $TEARDOWN_TIMEOUT_MS ms")
        }
        activeRenderer = null
    }

    @MainThread
    fun attach(view: SurfaceView) {
        activeRenderer?.attach(view)
    }

    @MainThread
    fun detach() {
        activeRenderer?.detach()
    }

    fun start() {
        send { activeRenderer?.resume() }
    }

    fun stop() {
        send { activeRenderer?.pause() }
    }

    /** While stopped, runs one core step and a swap; true once drawn, false without a session or a surface. */
    suspend fun drawFrame(): Boolean {
        val renderer = activeRenderer ?: return false
        if (!isUsable()) return false
        return renderer.drawFrame()
    }

    suspend fun takeScreenshot(maxWidth: Int, maxHeight: Int): Bitmap {
        return execute { ScreenshotTaker.takeScreenshot(eglManager, maxWidth, maxHeight) }
    }

    suspend fun serializeState(): ByteArray {
        return execute { LibretroDroid.serializeState() }
    }

    suspend fun unserializeState(data: ByteArray): Boolean {
        return execute { LibretroDroid.unserializeState(data) }
    }

    suspend fun serializeStateWithoutTrailingZeros(): ByteArray {
        return execute { LibretroDroid.serializeStateWithoutTrailingZeros() }
    }

    suspend fun unserializeStateWithTrailingZeros(data: ByteArray): Boolean {
        return execute { LibretroDroid.unserializeStateWithTrailingZeros(data) }
    }

    suspend fun serializeSRAM(): ByteArray {
        return execute { LibretroDroid.serializeSRAM() }
    }

    suspend fun unserializeSRAM(data: ByteArray): Boolean {
        return execute { LibretroDroid.unserializeSRAM(data) }
    }

    suspend fun setCheat(index: Int, enabled: Boolean, code: String) {
        execute { LibretroDroid.setCheat(index, enabled, code) }
    }

    suspend fun reset() {
        execute { LibretroDroid.reset() }
    }

    suspend fun getControllers(): Array<Array<Controller>> {
        return execute { LibretroDroid.getControllers() }
    }

    suspend fun getDeclaredButtons(): IntArray {
        return execute { LibretroDroid.getDeclaredButtons() }
    }

    suspend fun getLoadErrors(): Array<String> {
        return execute { LibretroDroid.getLoadErrors() }
    }

    suspend fun isAudioAvailable(): Boolean {
        return execute { LibretroDroid.isAudioAvailable() }
    }

    suspend fun setControllerType(port: Int, type: Int) {
        execute { LibretroDroid.setControllerType(port, type) }
    }

    suspend fun getVariables(): Array<Variable> {
        return execute { LibretroDroid.getVariables() }
    }

    suspend fun updateVariables(vararg variables: Variable) {
        execute { variables.forEach { LibretroDroid.updateVariable(it) } }
    }

    suspend fun getAvailableDisks(): Int {
        return execute { LibretroDroid.availableDisks() }
    }

    suspend fun getCurrentDisk(): Int {
        return execute { LibretroDroid.currentDisk() }
    }

    suspend fun changeDisk(index: Int) {
        execute { LibretroDroid.changeDisk(index) }
    }

    fun sendKeyEvent(action: Int, keyCode: Int, port: Int = 0) {
        send { LibretroDroid.onKeyEvent(port, action, keyCode) }
    }

    fun sendMotionEvent(source: Int, xAxis: Float, yAxis: Float, port: Int = 0) {
        send { LibretroDroid.onMotionEvent(port, source, xAxis, yAxis) }
    }

    fun sendTouchEvent(x: Float, y: Float) {
        send { LibretroDroid.onTouchEvent(x, y) }
    }

    private fun isUsable(): Boolean {
        return gameLoaded && failure == null
    }

    /** Runs on the emulation thread after the game load, so usability is checked there, not when posting. */
    private fun send(action: () -> Unit) {
        activeRenderer?.send {
            if (isUsable()) action()
        }
    }

    private suspend fun <T> execute(action: () -> T): T {
        val renderer = activeRenderer
        if (renderer == null) {
            throw IllegalStateException("No session is active")
        }
        return renderer.execute {
            if (!isUsable()) {
                throw IllegalStateException("No game loaded", failure)
            }
            action()
        }
    }

    private fun emitFrame() {
        frameEvents.tryEmit(Unit)
    }

    private fun fail(error: Throwable) {
        if (failure != null) return
        failure = error
        errorEvents.tryEmit(error)
        val failedRenderer = activeRenderer
        runOnUIThread {
            if (activeRenderer === failedRenderer) failedRenderer?.stop()
        }
    }

    private fun initialize(manager: EGLManager, initialSram: ByteArray? = null, initialState: InitialState? = null) {
        LibretroDroid.create(
            config.glesVersion.value,
            config.coreFilePath,
            config.systemDirectory,
            config.savesDirectory,
            config.variables,
            config.shader.toNativeShader(),
            config.refreshRate,
            config.preferLowLatencyAudio,
            config.game is SessionConfig.GameSource.VirtualFiles,
            config.enableMicrophone,
            false,
            config.immersiveMode,
            config.language,
        )

        LibretroDroid.setAudioEnabled(audioEnabled)
        LibretroDroid.setFrameSpeed(frameSpeed)
        LibretroDroid.setViewport(viewport.left, viewport.top, viewport.width(), viewport.height())
        LibretroDroid.setRumbleEnabled(config.rumbleEventsEnabled)
        LibretroDroid.setViewportAlignment(viewportAlignment.value)

        when (val game = config.game) {
            is SessionConfig.GameSource.Path -> LibretroDroid.loadGameFromPath(game.path)
            is SessionConfig.GameSource.Bytes -> LibretroDroid.loadGameFromBytes(game.bytes)
            is SessionConfig.GameSource.VirtualFiles -> LibretroDroid.loadGameFromVirtualFiles(
                game.files.map { DetachedVirtualFile(it.virtualPath, it.fileDescriptor.detachFd()) }
            )
        }

        initialSram?.let { LibretroDroid.unserializeSRAM(it) }

        LibretroDroid.onContextCreated()
        gameLoaded = true

        initialState?.let { state ->
            activeRenderer?.renderInitialFrame(manager)
            if (LibretroDroid.availableDisks() > 1 && LibretroDroid.currentDisk() != state.diskIndex) {
                LibretroDroid.changeDisk(state.diskIndex)
            }
            LibretroDroid.unserializeState(state.data)
        }
    }

    const val MOTION_SOURCE_DPAD = LibretroDroid.MOTION_SOURCE_DPAD
    const val MOTION_SOURCE_ANALOG_LEFT = LibretroDroid.MOTION_SOURCE_ANALOG_LEFT
    const val MOTION_SOURCE_ANALOG_RIGHT = LibretroDroid.MOTION_SOURCE_ANALOG_RIGHT
    const val MOTION_SOURCE_POINTER = LibretroDroid.MOTION_SOURCE_POINTER
    const val ERROR_LOAD_LIBRARY = LibretroDroid.ERROR_LOAD_LIBRARY
    const val ERROR_LOAD_GAME = LibretroDroid.ERROR_LOAD_GAME
    const val ERROR_GL_NOT_COMPATIBLE = LibretroDroid.ERROR_GL_NOT_COMPATIBLE
    const val ERROR_SERIALIZATION = LibretroDroid.ERROR_SERIALIZATION
    const val ERROR_CHEAT = LibretroDroid.ERROR_CHEAT
    const val ERROR_GENERIC = LibretroDroid.ERROR_GENERIC
}
