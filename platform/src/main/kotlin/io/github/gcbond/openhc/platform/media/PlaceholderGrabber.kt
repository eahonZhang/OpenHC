package io.github.gcbond.openhc.platform.media

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.gcbond.openhc.platform.log.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 占位输出的离屏 GL 抓帧：解码器不把帧送显时，照样画到一个 [SurfaceTexture] 上（和正常投屏走同一条
 * Surface 输出路径，不受解码器输出私有颜色格式影响），自己用独立的 EGL 上下文把最新一帧画到 FBO 再读成位图。
 * 切回投屏前调 [takeSnapshotAsync] 拿最后一帧盖在视图上，新画面出来就撤掉。
 *
 * 线程：构造时起一个自己的 HandlerThread（带 EGL 上下文，一直 current）。SurfaceTexture 的帧回调、
 * updateTexImage 和抓帧都在这条线程上串行执行；[takeSnapshotAsync] 不阻塞调用线程，抓完后在这条线程上回调。
 * FBO、抓帧纹理、读回缓冲和位图都跨次复用，避免每取一次快照临时分配约 15MB。
 * 用完调 [release] 释放 Surface、SurfaceTexture 和 EGL 资源；只销毁自己的上下文，不终止共享的默认 EGL display。
 */
internal class PlaceholderGrabber(private val width: Int, private val height: Int) {

    private val thread = HandlerThread("OpenHC-PlaceholderGL").also { it.start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var closed = false
    private val releaseLock = Any()

    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null
    private var glReady = false

    private var program = 0
    private var posLoc = -1
    private var texLoc = -1
    private var matrixLoc = -1
    private var samplerLoc = -1
    private val positions: FloatBuffer = floatBufferOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )
    private val texCoords: FloatBuffer = floatBufferOf(
        0f, 0f,
        1f, 0f,
        0f, 1f,
        1f, 1f,
    )

    private var textureName = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var placeholderSurface: Surface? = null
    private var hasFrame = false

    // 抓帧资源跨次复用：FBO、离屏纹理、读回用的 direct buffer 和两张轮换的位图（调用方允许时覆盖上一张
    // 之前那张，不碰最近一次交出去的位图，渲染线程可能还在画它），避免每取一次快照就临时分配约 15MB。
    private var fboName = 0
    private var fboTextureName = 0
    private var pixelBuffer: ByteBuffer? = null
    private var lastBitmap: Bitmap? = null
    private var spareBitmap: Bitmap? = null

    val surface: Surface
        get() = placeholderSurface ?: throw IllegalStateException("占位 Surface 还没就绪")

    init {
        var failure: Throwable? = null
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                initGl()
                // 构造已经超时放弃（closed）但初始化晚到并成功了：把刚建好的 GL 资源收掉，别泄漏。
                if (closed) releaseGl()
            } catch (t: Throwable) {
                failure = t
                releaseGl()
            } finally {
                latch.countDown()
            }
        }
        if (!posted || !latch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            closed = true
            // 初始化任务可能恰好在超时和置 closed 之间走完 `if (closed)` 检查：再排一个释放任务，
            // 它在初始化任务之后、quitSafely 之前在同一线程执行；releaseGl 可重复调用，重复释放也安全。
            if (posted) handler.post { releaseGl() }
            thread.quitSafely()
            throw IllegalStateException("占位 GL 线程初始化超时")
        }
        failure?.let {
            closed = true
            thread.quitSafely()
            throw IllegalStateException("占位 GL 初始化失败：${it.message ?: it.javaClass.simpleName}", it)
        }
    }

    private fun initGl() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == null || display == EGL14.EGL_NO_DISPLAY) {
            throw IllegalStateException("拿不到 EGL display")
        }
        eglDisplay = display
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw IllegalStateException("EGL 初始化失败")
        }
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, configs.size, numConfigs, 0) ||
            numConfigs[0] <= 0
        ) {
            throw IllegalStateException("没有可用的 EGL 配置")
        }
        val config = configs[0] ?: throw IllegalStateException("没有可用的 EGL 配置")
        val context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            throw IllegalStateException("建不了 EGL 上下文")
        }
        eglContext = context
        val pbuffer = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) {
            throw IllegalStateException("建不了 EGL pbuffer")
        }
        eglSurface = pbuffer
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            throw IllegalStateException("EGL 上下文切不过去")
        }
        glReady = true

        buildProgram()

        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        if (names[0] == 0) throw IllegalStateException("建不了外部纹理")
        textureName = names[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureName)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // 构造必须在 EGL 上下文 current 的线程上做（纹理名属于这个上下文）；帧回调直接排在这条线程的队列里。
        @Suppress("DEPRECATION")
        val st = SurfaceTexture(textureName)
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        surfaceTexture = st
        placeholderSurface = Surface(st)
    }

    private fun buildProgram() {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val p = GLES20.glCreateProgram()
        if (p == 0) throw IllegalStateException("建不了着色器程序")
        GLES20.glAttachShader(p, vertex)
        GLES20.glAttachShader(p, fragment)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw IllegalStateException("着色器链接失败：$log")
        }
        program = p
        posLoc = GLES20.glGetAttribLocation(p, "aPos")
        texLoc = GLES20.glGetAttribLocation(p, "aTexCoord")
        matrixLoc = GLES20.glGetUniformLocation(p, "uSTMatrix")
        samplerLoc = GLES20.glGetUniformLocation(p, "sTexture")
        if (posLoc < 0 || texLoc < 0 || matrixLoc < 0 || samplerLoc < 0) {
            throw IllegalStateException("着色器变量位置不对：pos=$posLoc tex=$texLoc matrix=$matrixLoc sampler=$samplerLoc")
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw IllegalStateException("建不了着色器")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("着色器编译失败：$log")
        }
        return shader
    }

    /** 解码器往占位 Surface 画了一帧：把纹理更新到最新一帧（旧的缓冲随之还给 SurfaceTexture）。 */
    private fun onFrameAvailable() {
        if (closed) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            hasFrame = true
        } catch (e: RuntimeException) {
            // 更新失败（例如 SurfaceTexture 已释放/缓冲异常）：不能留着旧的 hasFrame 把上一帧当成最新帧抓走。
            hasFrame = false
        }
    }

    /**
     * 异步抓帧：把抓帧任务排到 GL 线程并立刻返回 true，完成后在 GL 线程回调结果（还没收到过帧、
     * 不在 GL 状态、出错或期间已关闭都给 null）。已关闭或任务没排上时直接返回 false、不回调，
     * 调用方可以马上走正常路径。不阻塞调用线程，也不等 GL 线程。
     * [reusePrevious] 为 true 时用两张位图轮换：覆盖的是上上次返回的那张，最近一次返回的位图原样保留，
     * 免得调用方撤掉快照后渲染线程还在画它时被改花（调用方仍需保证同一时间只有一个请求在途），省掉一次约 8MB
     * 的位图分配。
     */
    fun takeSnapshotAsync(reusePrevious: Boolean = false, callback: (Bitmap?) -> Unit): Boolean {
        if (closed) return false
        val posted = handler.post {
            if (closed) {
                callback(null)
                return@post
            }
            val bitmap = try {
                renderSnapshot(reusePrevious)
            } catch (t: Throwable) {
                Log.w(TAG, "取占位快照失败：${t.message ?: t.javaClass.simpleName}")
                null
            }
            callback(if (closed) null else bitmap)
        }
        return posted
    }

    /**
     * 抓帧器转为后台预建、等下次切到占位再复用时调用：清掉上一轮留在纹理里的帧标记，
     * 下次切回占位要等新帧画上来才抓快照，不把上一轮隐藏时的旧帧当最新画面。任意线程可调。
     */
    fun clearFrameForReuse() {
        if (closed) return
        handler.post {
            if (!closed) hasFrame = false
        }
    }

    /** 第一次抓帧时建好 FBO、离屏纹理和读回缓冲；尺寸固定，之后一直复用。 */
    private fun ensureRenderTarget() {
        if (fboName == 0) {
            val names = IntArray(1)
            GLES20.glGenFramebuffers(1, names, 0)
            if (names[0] == 0) throw IllegalStateException("建不了 FBO")
            fboName = names[0]
        }
        if (fboTextureName == 0) {
            val names = IntArray(1)
            GLES20.glGenTextures(1, names, 0)
            if (names[0] == 0) throw IllegalStateException("建不了 FBO 纹理")
            fboTextureName = names[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTextureName)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboName)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, fboTextureName, 0,
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                // 清掉半成品，下次重新建。
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDeleteTextures(1, intArrayOf(fboTextureName), 0)
                GLES20.glDeleteFramebuffers(1, intArrayOf(fboName), 0)
                fboTextureName = 0
                fboName = 0
                throw IllegalStateException("FBO 不完整：${Integer.toHexString(status)}")
            }
        }
        if (pixelBuffer == null) {
            pixelBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        }
    }

    private fun renderSnapshot(reusePrevious: Boolean): Bitmap? {
        if (!hasFrame) return null
        val st = surfaceTexture ?: return null
        if (!glReady || width <= 0 || height <= 0) return null
        val matrix = FloatArray(16)
        st.getTransformMatrix(matrix)
        try {
            ensureRenderTarget()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboName)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            GLES20.glColorMask(true, true, true, true)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureName)
            GLES20.glUniform1i(samplerLoc, 0)
            GLES20.glUniformMatrix4fv(matrixLoc, 1, false, matrix, 0)
            positions.position(0)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, positions)
            GLES20.glEnableVertexAttribArray(posLoc)
            texCoords.position(0)
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)
            GLES20.glEnableVertexAttribArray(texLoc)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(posLoc)
            GLES20.glDisableVertexAttribArray(texLoc)
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
            val pixels = pixelBuffer ?: throw IllegalStateException("抓帧缓冲没建好")
            pixels.position(0)
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            val error = GLES20.glGetError()
            if (error != GLES20.GL_NO_ERROR) {
                throw IllegalStateException("glReadPixels 出错：${Integer.toHexString(error)}")
            }
            pixels.position(0)
            val reusable = if (reusePrevious) spareBitmap?.takeIf { !it.isRecycled } else null
            val bitmap = reusable ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(pixels)
            bitmap.setHasAlpha(false)
            // 拷贝成功后才轮换：新返回的成为最近一张，原来最近那张留作下次覆盖的备用，保证最近交出去的永远不被覆盖；
            // 拷贝失败时不推进状态，免得把上一张交出去的有效位图当成备用给下次覆盖。
            spareBitmap = lastBitmap
            lastBitmap = bitmap
            return bitmap
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
    }

    /** 释放占位 Surface 和 GL 资源；可重复调用，任意线程。 */
    fun release() {
        if (!markClosed()) return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                releaseGl()
            } finally {
                latch.countDown()
            }
        }
        if (posted) latch.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    /**
     * 异步释放：提交释放任务就返回，不等 GL 线程。调用方还拿着自己的锁（例如解码器锁）时用，
     * 避免 [release] 最长 2 秒的等待把锁卡住；GL 线程执行完释放任务后自己退出。
     */
    fun releaseAsync() {
        if (!markClosed()) return
        val posted = handler.post {
            try {
                releaseGl()
            } finally {
                thread.quitSafely()
            }
        }
        if (!posted) thread.quitSafely()
    }

    /** 标记关闭；并发调用 release/releaseAsync 时只让一个真正去释放。 */
    private fun markClosed(): Boolean = synchronized(releaseLock) {
        if (closed) {
            false
        } else {
            closed = true
            true
        }
    }

    private fun releaseGl() {
        try {
            placeholderSurface?.release()
        } catch (e: RuntimeException) {
            // 已经释放了也没关系。
        }
        placeholderSurface = null
        try {
            surfaceTexture?.setOnFrameAvailableListener(null)
        } catch (e: RuntimeException) {
            // 忽略。
        }
        try {
            surfaceTexture?.release()
        } catch (e: RuntimeException) {
            // 忽略。
        }
        surfaceTexture = null
        if (glReady) {
            if (textureName != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(textureName), 0)
                textureName = 0
            }
            if (fboTextureName != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(fboTextureName), 0)
                fboTextureName = 0
            }
            if (fboName != 0) {
                GLES20.glDeleteFramebuffers(1, intArrayOf(fboName), 0)
                fboName = 0
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
        }
        val display = eglDisplay
        if (display != null && display != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != null && eglSurface != null) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            eglSurface?.let {
                if (it != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, it)
            }
            eglContext?.let {
                if (it != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, it)
            }
            // 不能调 eglTerminate：默认 display 可能和视图的 GLSurfaceView、别的抓帧器共用，
            // 按 EGL 规范会把那个 display 上的所有上下文都销毁掉；只解绑本线程的 EGL 状态即可。
            EGL14.eglReleaseThread()
        }
        eglSurface = null
        eglContext = null
        eglDisplay = null
        glReady = false
        hasFrame = false
        fboName = 0
        fboTextureName = 0
        pixelBuffer = null
        lastBitmap = null
        spareBitmap = null
    }

    private companion object {
        const val TAG = "OpenHC-PlaceholderGL"
        const val INIT_TIMEOUT_MS = 3000L
        const val RELEASE_TIMEOUT_MS = 2000L

        const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec2 aTexCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTex;
            void main() {
                // 上下翻转画：glReadPixels 第一行对应 FBO 最下面一行，翻过来后正好是画面顶行，位图不用再倒行。
                gl_Position = vec4(aPos.x, -aPos.y, 0.0, 1.0);
                vTex = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTex;
            void main() {
                gl_FragColor = vec4(texture2D(sTexture, vTex).rgb, 1.0);
            }
        """

        fun floatBufferOf(vararg values: Float): FloatBuffer {
            val buffer = ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(values)
            buffer.position(0)
            return buffer
        }
    }
}
