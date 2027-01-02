package com.myseng.app.live

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Bộ ghép hình GPU siêu nhẹ (EGL14 + OpenGL ES 2.0, zero-copy SurfaceTexture).
 * - Không bao giờ đọc pixel về CPU (không glReadPixels).
 * - Luôn xóa nền đen trước khi vẽ -> mất toàn bộ nguồn vẫn phát nền đen liên tục.
 * - Vẽ cùng lúc ra Surface của bộ mã hóa (khi live) và SurfaceView preview (khi mở UI).
 */
class LiveGlCompositor {
    private class OesEntry(
        val texId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
        val texMatrix: FloatArray = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
        val frameAvailable: AtomicBoolean = AtomicBoolean(false),
        @Volatile var hasFrame: Boolean = false,
        @Volatile var srcW: Int = 16,
        @Volatile var srcH: Int = 9
    )

    private class Tex2dEntry(
        val texId: Int,
        val version: Long,
        val srcW: Int,
        val srcH: Int
    )

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var encoderSurface: Surface? = null
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderW = 1280
    private var encoderH = 720

    private var previewSurface: Surface? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 0
    private var previewH = 0

    private var progOes = 0
    private var oesPosLoc = 0
    private var oesTexLoc = 0
    private var oesMatLoc = 0
    private var oesAlphaLoc = 0
    private var oesChromaKeyLoc = 0
    private var oesChromaLoc = 0

    private var prog2d = 0
    private var t2dPosLoc = 0
    private var t2dTexLoc = 0
    private var t2dAlphaLoc = 0
    private var t2dChromaKeyLoc = 0
    private var t2dChromaLoc = 0

    private val oesEntries = ConcurrentHashMap<String, OesEntry>()
    private val tex2dEntries = HashMap<String, Tex2dEntry>()
    // Khung hình mới nhất của lớp Liên kết (WebView vẽ ra Bitmap), do luồng UI gửi sang.
    private val pendingLinkFrames = ConcurrentHashMap<String, Bitmap>()
    private val identityMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val quadVertices = FloatArray(8)
    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val texBufOes: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            // Quad order: TL, TR, BL, BR -> SurfaceTexture origin at bottom-left
            put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            position(0)
        }
    private val texBuf2d: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            // Quad order: TL, TR, BL, BR -> Bitmap origin at top-left
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    private var initialized = false

    fun init() {
        if (initialized) return
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Không mở được EGL display" }
        val vers = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, vers, 0, vers, 1)) { "eglInitialize thất bại" }

        val attribRecordable = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val attribFallback = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribRecordable, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
            check(EGL14.eglChooseConfig(eglDisplay, attribFallback, 0, configs, 0, 1, num, 0) && num[0] > 0) {
                "Không tìm thấy EGLConfig phù hợp"
            }
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext thất bại" }

        val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0)
        check(dummySurface != EGL14.EGL_NO_SURFACE) { "Không tạo được pbuffer EGL" }
        makeCurrent(dummySurface)

        progOes = createProgram(VERT_OES, FRAG_OES)
        oesPosLoc = GLES20.glGetAttribLocation(progOes, "aPos")
        oesTexLoc = GLES20.glGetAttribLocation(progOes, "aTex")
        oesMatLoc = GLES20.glGetUniformLocation(progOes, "uTexMatrix")
        oesAlphaLoc = GLES20.glGetUniformLocation(progOes, "uAlpha")
        oesChromaKeyLoc = GLES20.glGetUniformLocation(progOes, "uKeyChroma")
        oesChromaLoc = GLES20.glGetUniformLocation(progOes, "uChroma")

        prog2d = createProgram(VERT_2D, FRAG_2D)
        t2dPosLoc = GLES20.glGetAttribLocation(prog2d, "aPos")
        t2dTexLoc = GLES20.glGetAttribLocation(prog2d, "aTex")
        t2dAlphaLoc = GLES20.glGetUniformLocation(prog2d, "uAlpha")
        t2dChromaKeyLoc = GLES20.glGetUniformLocation(prog2d, "uKeyChroma")
        t2dChromaLoc = GLES20.glGetUniformLocation(prog2d, "uChroma")

        initialized = true
    }

    fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
        if (!initialized) return
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(dummySurface)
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        encoderSurface = surface
        encoderW = width
        encoderH = height
        if (surface != null && surface.isValid) {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            encoderEglSurface = runCatching {
                EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
            }.getOrDefault(EGL14.EGL_NO_SURFACE)
        }
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        if (!initialized) return
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(dummySurface)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
        previewSurface = surface
        previewW = width
        previewH = height
        if (surface != null && surface.isValid && width > 0 && height > 0) {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            previewEglSurface = runCatching {
                EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
            }.getOrDefault(EGL14.EGL_NO_SURFACE)
        }
    }

    fun createInputSurface(layerId: String, defaultW: Int, defaultH: Int): Surface {
        check(initialized) { "Compositor chưa khởi tạo" }
        releaseInputSurface(layerId)
        makeCurrent(dummySurface)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(texId)
        st.setDefaultBufferSize(defaultW.coerceAtLeast(16), defaultH.coerceAtLeast(16))
        val entry = OesEntry(texId, st, Surface(st), srcW = defaultW.coerceAtLeast(1), srcH = defaultH.coerceAtLeast(1))
        st.setOnFrameAvailableListener { entry.frameAvailable.set(true) }
        oesEntries[layerId] = entry
        return entry.surface
    }

    fun updateInputSize(layerId: String, w: Int, h: Int) {
        val e = oesEntries[layerId] ?: return
        if (w > 0 && h > 0) {
            e.srcW = w
            e.srcH = h
            runCatching { e.surfaceTexture.setDefaultBufferSize(w, h) }
        }
    }

    fun markInputOffline(layerId: String) {
        oesEntries[layerId]?.hasFrame = false
    }

    /** Gửi ảnh chụp WebView mới nhất cho lớp liên kết; compositor sẽ tự tải lên GPU và giải phóng bitmap cũ. */
    fun submitLinkFrame(layerId: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val old = pendingLinkFrames.put(layerId, bitmap)
        if (old != null && old !== bitmap && !old.isRecycled) runCatching { old.recycle() }
    }

    fun dropLinkFrame(layerId: String) {
        val old = pendingLinkFrames.remove(layerId)
        if (old != null && !old.isRecycled) runCatching { old.recycle() }
    }

    fun releaseInputSurface(layerId: String) {
        val e = oesEntries.remove(layerId) ?: return
        if (initialized) {
            runCatching {
                makeCurrent(dummySurface)
                GLES20.glDeleteTextures(1, intArrayOf(e.texId), 0)
            }
        }
        runCatching { e.surface.release() }
        runCatching { e.surfaceTexture.release() }
    }

    fun renderFrame(
        layers: List<LiveLayer>,
        canvasW: Int,
        canvasH: Int,
        ptsNs: Long,
        onlineVideoIds: Set<String>
    ) {
        if (!initialized) return
        val drawEncoder = encoderEglSurface != EGL14.EGL_NO_SURFACE
        val drawPreview = previewEglSurface != EGL14.EGL_NO_SURFACE
        if (!drawEncoder && !drawPreview) return

        // Cập nhật texture đầu vào trên EGL context hiện hành (mỗi frame chỉ updateTexImage khi có frame mới)
        makeCurrent(if (drawEncoder) encoderEglSurface else previewEglSurface)
        for (entry in oesEntries.values) {
            if (entry.frameAvailable.compareAndSet(true, false)) {
                runCatching {
                    entry.surfaceTexture.updateTexImage()
                    entry.surfaceTexture.getTransformMatrix(entry.texMatrix)
                    entry.hasFrame = true
                }
            }
        }

        // Đồng bộ texture bitmap cho lớp Text / Image (chỉ tạo lại khi version thay đổi -> gần như 0% CPU)
        syncOverlayTextures(layers, canvasW, canvasH)

        if (drawEncoder) {
            makeCurrent(encoderEglSurface)
            drawScene(encoderW, encoderH, layers, onlineVideoIds)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
        if (drawPreview) {
            makeCurrent(previewEglSurface)
            drawScene(previewW, previewH, layers, onlineVideoIds)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }
    }

    private fun drawScene(outW: Int, outH: Int, layers: List<LiveLayer>, onlineVideoIds: Set<String>) {
        GLES20.glViewport(0, 0, outW, outH)
        // Luôn vẽ nền đen tuyệt đối trước — dù tất cả nguồn mất thì khung hình vẫn đen sạch.
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        val canvasAspect = if (outH > 0) outW.toFloat() / outH.toFloat() else 16f / 9f
        for (layer in layers) {
            if (!layer.visible || layer.opacity <= 0.01f) continue
            if (layer.type == SourceType.AUDIO_URL) continue
            val cx = layer.cropX.coerceIn(0f, 0.98f)
            val cy = layer.cropY.coerceIn(0f, 0.98f)
            val cw = layer.cropW.coerceIn(0.02f, 1f - cx)
            val ch = layer.cropH.coerceIn(0.02f, 1f - cy)
            if (layer.type.isVideoStream) {
                val entry = oesEntries[layer.id] ?: continue
                if (!entry.hasFrame || layer.id !in onlineVideoIds) continue
                val rect = computeRect(layer, entry.srcW * cw, entry.srcH * ch, canvasAspect)
                drawOesQuad(entry.texId, entry.texMatrix, rect, layer.opacity, layer, cx, cy, cw, ch)
            } else {
                val entry = tex2dEntries[layer.id] ?: continue
                val rect = computeRect(layer, entry.srcW * cw, entry.srcH * ch, canvasAspect)
                draw2dQuad(entry.texId, rect, layer.opacity, layer, cx, cy, cw, ch)
            }
        }
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun computeRect(layer: LiveLayer, srcW: Float, srcH: Float, canvasAspect: Float): RectF {
        if (!layer.fitCenter || srcW <= 0f || srcH <= 0f || layer.w <= 0f || layer.h <= 0f) {
            return RectF(layer.x, layer.y, layer.x + layer.w, layer.y + layer.h)
        }
        val boxAspect = (layer.w * canvasAspect) / layer.h
        val srcAspect = srcW / srcH
        return if (srcAspect > boxAspect) {
            val scaledH = layer.h * (boxAspect / srcAspect)
            val top = layer.y + (layer.h - scaledH) / 2f
            RectF(layer.x, top, layer.x + layer.w, top + scaledH)
        } else {
            val scaledW = layer.w * (srcAspect / boxAspect)
            val left = layer.x + (layer.w - scaledW) / 2f
            RectF(left, layer.y, left + scaledW, layer.y + layer.h)
        }
    }

    private fun setQuadFromNormRect(r: RectF) {
        val left = r.left * 2f - 1f
        val right = r.right * 2f - 1f
        val top = 1f - r.top * 2f
        val bottom = 1f - r.bottom * 2f
        quadVertices[0] = left; quadVertices[1] = top
        quadVertices[2] = right; quadVertices[3] = top
        quadVertices[4] = left; quadVertices[5] = bottom
        quadVertices[6] = right; quadVertices[7] = bottom
        quadBuffer.position(0)
        quadBuffer.put(quadVertices)
        quadBuffer.position(0)
    }

    private fun drawOesQuad(
        texId: Int,
        texMatrix: FloatArray,
        rect: RectF,
        alpha: Float,
        layer: LiveLayer,
        cx: Float, cy: Float, cw: Float, ch: Float
    ) {
        setQuadFromNormRect(rect)
        setOesTexCoordsCrop(cx, cy, cw, ch)
        GLES20.glUseProgram(progOes)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(oesMatLoc, 1, false, texMatrix, 0)
        GLES20.glUniform1f(oesAlphaLoc, alpha)
        applyChromaUniforms(oesChromaKeyLoc, oesChromaLoc, layer)
        GLES20.glEnableVertexAttribArray(oesPosLoc)
        GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
        GLES20.glEnableVertexAttribArray(oesTexLoc)
        GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBufOes)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(oesPosLoc)
        GLES20.glDisableVertexAttribArray(oesTexLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun draw2dQuad(
        texId: Int,
        rect: RectF,
        alpha: Float,
        layer: LiveLayer,
        cx: Float, cy: Float, cw: Float, ch: Float
    ) {
        setQuadFromNormRect(rect)
        set2dTexCoordsCrop(cx, cy, cw, ch)
        GLES20.glUseProgram(prog2d)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1f(t2dAlphaLoc, alpha)
        applyChromaUniforms(t2dChromaKeyLoc, t2dChromaLoc, layer)
        GLES20.glEnableVertexAttribArray(t2dPosLoc)
        GLES20.glVertexAttribPointer(t2dPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
        GLES20.glEnableVertexAttribArray(t2dTexLoc)
        GLES20.glVertexAttribPointer(t2dTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf2d)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(t2dPosLoc)
        GLES20.glDisableVertexAttribArray(t2dTexLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun set2dTexCoordsCrop(x: Float, y: Float, w: Float, h: Float) {
        texBuf2d.position(0)
        texBuf2d.put(x); texBuf2d.put(y)
        texBuf2d.put(x + w); texBuf2d.put(y)
        texBuf2d.put(x); texBuf2d.put(y + h)
        texBuf2d.put(x + w); texBuf2d.put(y + h)
        texBuf2d.position(0)
    }

    private fun setOesTexCoordsCrop(x: Float, y: Float, w: Float, h: Float) {
        // Ảnh OES có gốc tọa độ ở dưới-trái, còn crop tính từ trên-xuống.
        val top = 1f - y
        val bottom = 1f - (y + h)
        texBufOes.position(0)
        texBufOes.put(x); texBufOes.put(top)
        texBufOes.put(x + w); texBufOes.put(top)
        texBufOes.put(x); texBufOes.put(bottom)
        texBufOes.put(x + w); texBufOes.put(bottom)
        texBufOes.position(0)
    }

    private fun applyChromaUniforms(keyLoc: Int, chromaLoc: Int, layer: LiveLayer) {
        if (keyLoc < 0 || chromaLoc < 0) return
        if (layer.chromaKeyEnabled) {
            val color = layer.chromaKeyColor
            val r = Color.red(color) / 255f
            val g = Color.green(color) / 255f
            val b = Color.blue(color) / 255f
            val cb = -0.169f * r - 0.331f * g + 0.5f * b
            val cr = 0.5f * r - 0.419f * g - 0.081f * b
            val threshold = layer.chromaKeySimilarity.coerceIn(0f, 1f) * 0.5f
            val smooth = layer.chromaKeySmoothness.coerceIn(0f, 0.5f) * 0.5f
            GLES20.glUniform2f(keyLoc, cb, cr)
            GLES20.glUniform3f(chromaLoc, threshold, smooth, 1f)
        } else {
            GLES20.glUniform2f(keyLoc, 0f, 0f)
            GLES20.glUniform3f(chromaLoc, 0f, 0f, 0f)
        }
    }

    private fun syncOverlayTextures(layers: List<LiveLayer>, canvasW: Int, canvasH: Int) {
        val aliveIds = HashSet<String>()
        for (layer in layers) {
            if (layer.type.isVideoStream) continue
            aliveIds.add(layer.id)
            val existing = tex2dEntries[layer.id]
            if (layer.type == SourceType.LINK) {
                // Mỗi frame chụp từ WebView được gửi sang qua pendingLinkFrames.
                val bmp = pendingLinkFrames.remove(layer.id) ?: continue
                if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
                    runCatching { bmp.recycle() }
                    continue
                }
                uploadOverlayTexture(layer, existing, bmp)
                runCatching { bmp.recycle() }
                continue
            }
            if (existing != null && existing.version == layer.version) continue

            val bmp = when (layer.type) {
                SourceType.TEXT -> renderTextBitmap(layer, canvasW, canvasH)
                SourceType.IMAGE -> decodeImageBitmap(layer.imagePath, max(canvasW, canvasH))
                else -> null
            } ?: continue
            uploadOverlayTexture(layer, existing, bmp)
            runCatching { bmp.recycle() }
        }
        val iter = tex2dEntries.entries.iterator()
        while (iter.hasNext()) {
            val (id, entry) = iter.next()
            if (id !in aliveIds) {
                GLES20.glDeleteTextures(1, intArrayOf(entry.texId), 0)
                iter.remove()
            }
        }
        val pendingIter = pendingLinkFrames.entries.iterator()
        while (pendingIter.hasNext()) {
            val (id, bmp) = pendingIter.next()
            if (id !in aliveIds) {
                pendingIter.remove()
                if (!bmp.isRecycled) runCatching { bmp.recycle() }
            }
        }
    }

    private fun uploadOverlayTexture(layer: LiveLayer, existing: Tex2dEntry?, bmp: Bitmap) {
        if (existing != null) {
            GLES20.glDeleteTextures(1, intArrayOf(existing.texId), 0)
        }
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        tex2dEntries[layer.id] = Tex2dEntry(texId, layer.version, bmp.width, bmp.height)
    }

    private fun renderTextBitmap(layer: LiveLayer, canvasW: Int, canvasH: Int): Bitmap {
        val text = layer.text.ifBlank { " " }
        val scale = (minOf(canvasW, canvasH) / 720f).coerceIn(0.6f, 2.5f)
        val pxSize = (layer.textSizeSp * scale).coerceIn(18f, 220f)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = layer.textColor
            textSize = pxSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (Color.alpha(layer.bgColor) < 40) {
                setShadowLayer(pxSize * 0.1f, 0f, pxSize * 0.05f, 0xCC000000.toInt())
            }
        }
        val maxTextW = (canvasW * 0.9f).roundToInt().coerceAtLeast(120)
        val lines = text.split('\n')
        val measuredW = lines.maxOfOrNull { paint.measureText(it) }?.roundToInt()?.coerceIn(24, maxTextW) ?: 100
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, measuredW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(true)
            .build()
        val padH = (pxSize * 0.45f).roundToInt()
        val padV = (pxSize * 0.28f).roundToInt()
        val bw = (layout.width + padH * 2).coerceIn(32, 2048)
        val bh = (layout.height + padV * 2).coerceIn(32, 1024)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (Color.alpha(layer.bgColor) > 0) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = layer.bgColor }
            val rad = pxSize * 0.28f
            c.drawRoundRect(RectF(0f, 0f, bw.toFloat(), bh.toFloat()), rad, rad, bgPaint)
        }
        c.save()
        c.translate(padH.toFloat(), padV.toFloat())
        layout.draw(c)
        c.restore()
        return bmp
    }

    private fun decodeImageBitmap(path: String, maxDim: Int): Bitmap? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.exists()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            val limit = maxDim.coerceIn(512, 2048)
            while (bounds.outWidth / sample > limit || bounds.outHeight / sample > limit) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(path, opts)
        }.getOrNull()
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
        }
    }

    fun release() {
        if (!initialized) return
        val ids = oesEntries.keys.toList()
        ids.forEach(::releaseInputSurface)
        tex2dEntries.values.forEach {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0) }
        }
        tex2dEntries.clear()
        pendingLinkFrames.values.forEach { bmp ->
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        pendingLinkFrames.clear()
        setEncoderSurface(null, encoderW, encoderH)
        setPreviewSurface(null, 0, 0)
        if (progOes != 0) GLES20.glDeleteProgram(progOes)
        if (prog2d != 0) GLES20.glDeleteProgram(prog2d)
        if (dummySurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, dummySurface)
        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        dummySurface = EGL14.EGL_NO_SURFACE
        initialized = false
    }

    private fun createProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "GL link error: ${GLES20.glGetProgramInfoLog(prog)}" }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val status = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "GL shader error: ${GLES20.glGetShaderInfoLog(sh)}" }
        return sh
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERT_OES = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uTexMatrix * aTex).xy;
            }
        """

        private const val FRAG_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            uniform float uAlpha;
            uniform vec2 uKeyChroma;
            uniform vec3 uChroma;
            void main() {
                vec4 c = texture2D(uTex, vTex);
                float key = 1.0;
                if (uChroma.z > 0.5) {
                    float cb = dot(c.rgb, vec3(-0.169, -0.331, 0.5));
                    float cr = dot(c.rgb, vec3(0.5, -0.419, -0.081));
                    float d = distance(vec2(cb, cr), uKeyChroma);
                    key = smoothstep(uChroma.x, uChroma.x + max(uChroma.y, 0.0001), d);
                }
                gl_FragColor = vec4(c.rgb, c.a * uAlpha * key);
            }
        """

        private const val VERT_2D = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = aTex;
            }
        """

        private const val FRAG_2D = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D uTex;
            uniform float uAlpha;
            uniform vec2 uKeyChroma;
            uniform vec3 uChroma;
            void main() {
                vec4 c = texture2D(uTex, vTex);
                float key = 1.0;
                if (uChroma.z > 0.5) {
                    float cb = dot(c.rgb, vec3(-0.169, -0.331, 0.5));
                    float cr = dot(c.rgb, vec3(0.5, -0.419, -0.081));
                    float d = distance(vec2(cb, cr), uKeyChroma);
                    key = smoothstep(uChroma.x, uChroma.x + max(uChroma.y, 0.0001), d);
                }
                gl_FragColor = vec4(c.rgb, c.a * uAlpha * key);
            }
        """
    }
}
