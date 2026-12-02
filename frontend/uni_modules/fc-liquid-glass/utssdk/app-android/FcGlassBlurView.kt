package uts.sdk.modules.fcLiquidGlass

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import io.dcloud.uts.console

/**
 * fc-liquid-glass Android 端「实时背景高斯模糊」自定义 View。
 *
 * 原理（blur behind）：
 *  1. 通过 Activity 拿到 decorView 作为被模糊的内容源；
 *  2. 借助 ViewTreeObserver.OnPreDrawListener，在每帧绘制前，把 decorView
 *     的内容按缩小比例绘制到一张离屏 Bitmap 上，并按本 View 在窗口中的坐标
 *     平移 canvas，使采集到的正好是本 View 覆盖区域下方的画面；
 *  3. 对采集到的 Bitmap 做高斯模糊（高版本用 RenderEffect，低版本用近似模糊）；
 *  4. 在 onDraw 中把模糊结果放大绘制为自身背景，再叠加半透明色，并做圆角裁剪。
 *
 * 为避免递归 / 反馈循环，采集时通过 isRendering 标志跳过绘制自身。
 */
class FcGlassBlurView : FrameLayout {

    private val hostActivity: Activity

    // ---- 配置项 ----
    private var blurRadiusPx: Float = 25f
    private var overlayColorInt: Int = Color.TRANSPARENT
    private var cornerRadiusPx: Float = 0f

    // ---- 采样 ----
    // 缩小采样比例：1/6，兼顾性能与效果（建议范围 1/4 ~ 1/8）
    private val downscale: Float = 6f

    // ---- 缓存的位图与画布 ----
    private var sourceBitmap: Bitmap? = null      // 采集原始（已缩小）内容
    private var blurredBitmap: Bitmap? = null     // 模糊结果
    private var internalCanvas: Canvas? = null    // 绘制 source 用的 canvas

    // ---- 绘制相关 ----
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val clipRect = RectF()

    // 本 View 在窗口中的坐标（复用数组，避免每帧分配）
    private val locationInWindow = IntArray(2)
    private val rootLocationInWindow = IntArray(2)

    // 采集时的标志位，避免把自身绘制进采集 Bitmap 造成反馈循环
    private var isRendering: Boolean = false

    // API 31+ 的 RenderNode（懒加载）
    private var renderNode: RenderNode? = null
    private var blurRenderNode: RenderNode? = null

    // 记录上一次采集所用的宽高，用于判断是否需要重建 Bitmap
    private var lastScaledWidth: Int = 0
    private var lastScaledHeight: Int = 0

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        // 在每帧绘制之前采集并模糊背景
        captureAndBlur()
        true
    }

    constructor(activity: Activity) : super(activity) {
        this.hostActivity = activity
        // 自身背景透明，内容由 onDraw 绘制
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
        console.log("[FcGlassBlurView] created")
    }

    // -------------------------------------------------------------------------
    // 对外 API（UTS 胶水层调用）
    // -------------------------------------------------------------------------

    /**
     * 更新配置。
     * @param blurRadius   模糊半径(px)
     * @param overlayColor 叠加色字符串，支持 #RRGGBB / #AARRGGBB / rgba(r,g,b,a)
     * @param cornerRadius 圆角半径(px)
     */
    fun updateConfig(blurRadius: Number, overlayColor: String, cornerRadius: Number) {
        this.blurRadiusPx = blurRadius.toFloat().coerceAtLeast(0f)
        this.cornerRadiusPx = cornerRadius.toFloat().coerceAtLeast(0f)
        this.overlayColorInt = parseColor(overlayColor)
        console.log(
            "[FcGlassBlurView] updateConfig blurRadius=" + this.blurRadiusPx +
                " overlayColor=" + overlayColor + " -> " + this.overlayColorInt +
                " cornerRadius=" + this.cornerRadiusPx
        )
        invalidate()
    }

    /**
     * 释放资源：移除监听、回收 Bitmap、释放 RenderNode。
     */
    fun release() {
        console.log("[FcGlassBlurView] release")
        removePreDrawListener()
        recycleBitmaps()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            renderNode?.discardDisplayList()
            blurRenderNode?.discardDisplayList()
            renderNode = null
            blurRenderNode = null
        }
    }

    // -------------------------------------------------------------------------
    // 生命周期
    // -------------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        addPreDrawListener()
    }

    override fun onDetachedFromWindow() {
        removePreDrawListener()
        recycleBitmaps()
        super.onDetachedFromWindow()
    }

    private fun addPreDrawListener() {
        val decor = getDecorView()
        if (decor != null) {
            val vto = decor.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
            }
        }
    }

    private fun removePreDrawListener() {
        val decor = getDecorView()
        if (decor != null) {
            val vto = decor.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(preDrawListener)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 采集 + 模糊
    // -------------------------------------------------------------------------

    private fun getDecorView(): View? {
        return try {
            hostActivity.window?.decorView
        } catch (e: Throwable) {
            console.log("[FcGlassBlurView] getDecorView error: " + e.message)
            null
        }
    }

    private fun captureAndBlur() {
        if (isRendering) {
            return
        }
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            return
        }
        val root = getDecorView() ?: return
        if (!isShown) {
            return
        }

        // 计算缩小后的尺寸（至少 1px）
        val scaledWidth = Math.max(1, Math.ceil((w / downscale).toDouble()).toInt())
        val scaledHeight = Math.max(1, Math.ceil((h / downscale).toDouble()).toInt())

        // 按需（重）建 Bitmap
        if (sourceBitmap == null || scaledWidth != lastScaledWidth || scaledHeight != lastScaledHeight) {
            recycleBitmaps()
            try {
                sourceBitmap = Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
                blurredBitmap = Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
            } catch (e: Throwable) {
                console.log("[FcGlassBlurView] createBitmap error: " + e.message)
                sourceBitmap = null
                blurredBitmap = null
                return
            }
            internalCanvas = Canvas(sourceBitmap!!)
            lastScaledWidth = scaledWidth
            lastScaledHeight = scaledHeight
        }

        val src = sourceBitmap ?: return
        val canvas = internalCanvas ?: return

        // 计算本 View 相对于 root（decorView）的偏移
        try {
            getLocationInWindow(locationInWindow)
            root.getLocationInWindow(rootLocationInWindow)
        } catch (e: Throwable) {
            console.log("[FcGlassBlurView] getLocation error: " + e.message)
            return
        }
        val dx = (locationInWindow[0] - rootLocationInWindow[0]).toFloat()
        val dy = (locationInWindow[1] - rootLocationInWindow[1]).toFloat()

        // 采集：把 root 内容按缩小比例绘制到 src，跳过自身
        isRendering = true
        try {
            src.eraseColor(Color.TRANSPARENT)
            canvas.save()
            val scale = 1f / downscale
            // 先缩放，再平移到本 View 覆盖区域的左上角
            canvas.scale(scale, scale)
            canvas.translate(-dx, -dy)
            root.draw(canvas)
            canvas.restore()
        } catch (e: Throwable) {
            console.log("[FcGlassBlurView] capture draw error: " + e.message)
            isRendering = false
            return
        }
        isRendering = false

        // 模糊
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurWithRenderEffect(src)
            } else {
                val result = stackBlur(src, Math.max(1, (blurRadiusPx / downscale).toInt()))
                if (result != null) {
                    blurredBitmap = result
                }
            }
        } catch (e: Throwable) {
            console.log("[FcGlassBlurView] blur error: " + e.message)
        }

        // 触发自身重绘
        invalidate()
    }

    /**
     * API 31 (Android 12)+：使用 RenderEffect + RenderNode 做硬件高斯模糊。
     * 将模糊结果回读到 blurredBitmap，供 onDraw 使用。
     */
    private fun blurWithRenderEffect(src: Bitmap) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return
        }
        val node = renderNode ?: RenderNode("fcGlassBlur").also { renderNode = it }
        val sw = src.width
        val sh = src.height
        node.setPosition(0, 0, sw, sh)

        // 半径需 > 0
        val radius = (blurRadiusPx / downscale).coerceAtLeast(0.5f)
        val effect = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
        node.setRenderEffect(effect)

        val rc = node.beginRecording()
        try {
            rc.drawBitmap(src, 0f, 0f, null)
        } finally {
            node.endRecording()
        }

        // 通过第二个 RenderNode + HardwareRenderer 无法直接回读，改用把带 effect 的
        // node 绘制到一个 HardwareBitmap 的 Canvas。API 29+ 支持 Canvas.drawRenderNode。
        var out = blurredBitmap
        if (out == null || out.width != sw || out.height != sh) {
            out = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            blurredBitmap = out
        }
        out.eraseColor(Color.TRANSPARENT)
        val c = Canvas(out)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c.isHardwareAccelerated) {
            c.drawRenderNode(node)
        } else {
            // 软件 canvas 不支持 drawRenderNode 的 effect，降级用近似模糊
            val fallback = stackBlur(src, Math.max(1, radius.toInt()))
            if (fallback != null) {
                blurredBitmap = fallback
            }
        }
    }

    /**
     * 低版本（< API 31）的近似高斯模糊：Stack Blur 算法（纯 Kotlin，无 RenderScript 依赖）。
     * 直接在传入 bitmap 上原地模糊并返回。
     */
    private fun stackBlur(sentBitmap: Bitmap, radius: Int): Bitmap? {
        if (radius < 1) {
            return sentBitmap
        }
        val bitmap: Bitmap = try {
            sentBitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        } catch (e: Throwable) {
            console.log("[FcGlassBlurView] stackBlur copy error: " + e.message)
            return null
        }

        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)

        val wm = w - 1
        val hm = h - 1
        val wh = w * h
        val div = radius + radius + 1

        val r = IntArray(wh)
        val g = IntArray(wh)
        val b = IntArray(wh)
        var rsum: Int
        var gsum: Int
        var bsum: Int
        var x: Int
        var y: Int
        var i: Int
        var p: Int
        var yp: Int
        var yi: Int
        var yw: Int
        val vmin = IntArray(Math.max(w, h))

        var divsum = (div + 1) shr 1
        divsum *= divsum
        val dv = IntArray(256 * divsum)
        i = 0
        while (i < 256 * divsum) {
            dv[i] = i / divsum
            i++
        }

        yi = 0
        yw = yi

        val stack = Array(div) { IntArray(3) }
        var stackpointer: Int
        var stackstart: Int
        var sir: IntArray
        var rbs: Int
        val r1 = radius + 1
        var routsum: Int
        var goutsum: Int
        var boutsum: Int
        var rinsum: Int
        var ginsum: Int
        var binsum: Int

        y = 0
        while (y < h) {
            bsum = 0
            gsum = bsum
            rsum = gsum
            boutsum = rsum
            goutsum = boutsum
            routsum = goutsum
            binsum = routsum
            ginsum = binsum
            rinsum = ginsum
            i = -radius
            while (i <= radius) {
                p = pix[yi + Math.min(wm, Math.max(i, 0))]
                sir = stack[i + radius]
                sir[0] = (p and 0xff0000) shr 16
                sir[1] = (p and 0x00ff00) shr 8
                sir[2] = (p and 0x0000ff)
                rbs = r1 - Math.abs(i)
                rsum += sir[0] * rbs
                gsum += sir[1] * rbs
                bsum += sir[2] * rbs
                if (i > 0) {
                    rinsum += sir[0]
                    ginsum += sir[1]
                    binsum += sir[2]
                } else {
                    routsum += sir[0]
                    goutsum += sir[1]
                    boutsum += sir[2]
                }
                i++
            }
            stackpointer = radius

            x = 0
            while (x < w) {
                r[yi] = dv[rsum]
                g[yi] = dv[gsum]
                b[yi] = dv[bsum]

                rsum -= routsum
                gsum -= goutsum
                bsum -= boutsum

                stackstart = stackpointer - radius + div
                sir = stack[stackstart % div]

                routsum -= sir[0]
                goutsum -= sir[1]
                boutsum -= sir[2]

                if (y == 0) {
                    vmin[x] = Math.min(x + radius + 1, wm)
                }
                p = pix[yw + vmin[x]]

                sir[0] = (p and 0xff0000) shr 16
                sir[1] = (p and 0x00ff00) shr 8
                sir[2] = (p and 0x0000ff)

                rinsum += sir[0]
                ginsum += sir[1]
                binsum += sir[2]

                rsum += rinsum
                gsum += ginsum
                bsum += binsum

                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer % div]

                routsum += sir[0]
                goutsum += sir[1]
                boutsum += sir[2]

                rinsum -= sir[0]
                ginsum -= sir[1]
                binsum -= sir[2]

                yi++
                x++
            }
            yw += w
            y++
        }

        x = 0
        while (x < w) {
            bsum = 0
            gsum = bsum
            rsum = gsum
            boutsum = rsum
            goutsum = boutsum
            routsum = goutsum
            binsum = routsum
            ginsum = binsum
            rinsum = ginsum
            yp = -radius * w
            i = -radius
            while (i <= radius) {
                yi = Math.max(0, yp) + x

                sir = stack[i + radius]

                sir[0] = r[yi]
                sir[1] = g[yi]
                sir[2] = b[yi]

                rbs = r1 - Math.abs(i)

                rsum += r[yi] * rbs
                gsum += g[yi] * rbs
                bsum += b[yi] * rbs

                if (i > 0) {
                    rinsum += sir[0]
                    ginsum += sir[1]
                    binsum += sir[2]
                } else {
                    routsum += sir[0]
                    goutsum += sir[1]
                    boutsum += sir[2]
                }

                if (i < hm) {
                    yp += w
                }
                i++
            }
            yi = x
            stackpointer = radius
            y = 0
            while (y < h) {
                pix[yi] = (0xff shl 24) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]

                rsum -= routsum
                gsum -= goutsum
                bsum -= boutsum

                stackstart = stackpointer - radius + div
                sir = stack[stackstart % div]

                routsum -= sir[0]
                goutsum -= sir[1]
                boutsum -= sir[2]

                if (x == 0) {
                    vmin[y] = Math.min(y + r1, hm) * w
                }
                p = x + vmin[y]

                sir[0] = r[p]
                sir[1] = g[p]
                sir[2] = b[p]

                rinsum += sir[0]
                ginsum += sir[1]
                binsum += sir[2]

                rsum += rinsum
                gsum += ginsum
                bsum += binsum

                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer]

                routsum += sir[0]
                goutsum += sir[1]
                boutsum += sir[2]

                rinsum -= sir[0]
                ginsum -= sir[1]
                binsum -= sir[2]

                yi += w
                y++
            }
            x++
        }

        bitmap.setPixels(pix, 0, w, 0, 0, w, h)
        return bitmap
    }

    // -------------------------------------------------------------------------
    // 绘制
    // -------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        // 采集阶段跳过自身绘制，防止反馈循环
        if (isRendering) {
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            super.onDraw(canvas)
            return
        }

        val saveCount = canvas.save()

        // 圆角裁剪
        if (cornerRadiusPx > 0f) {
            clipRect.set(0f, 0f, w, h)
            clipPath.reset()
            clipPath.addRoundRect(clipRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            canvas.clipPath(clipPath)
        }

        // 绘制模糊背景（放大填充）
        val blurred = blurredBitmap
        if (blurred != null && !blurred.isRecycled) {
            val sw = blurred.width.toFloat()
            val sh = blurred.height.toFloat()
            if (sw > 0f && sh > 0f) {
                canvas.save()
                canvas.scale(w / sw, h / sh)
                canvas.drawBitmap(blurred, 0f, 0f, bitmapPaint)
                canvas.restore()
            }
        }

        // 叠加半透明色
        if (Color.alpha(overlayColorInt) > 0) {
            overlayPaint.color = overlayColorInt
            overlayPaint.style = Paint.Style.FILL
            if (cornerRadiusPx > 0f) {
                canvas.drawRoundRect(0f, 0f, w, h, cornerRadiusPx, cornerRadiusPx, overlayPaint)
            } else {
                canvas.drawRect(0f, 0f, w, h, overlayPaint)
            }
        }

        canvas.restoreToCount(saveCount)

        super.onDraw(canvas)
    }

    // -------------------------------------------------------------------------
    // 工具方法
    // -------------------------------------------------------------------------

    private fun recycleBitmaps() {
        try {
            sourceBitmap?.recycle()
            blurredBitmap?.recycle()
        } catch (e: Throwable) {
            // ignore
        }
        sourceBitmap = null
        blurredBitmap = null
        internalCanvas = null
        lastScaledWidth = 0
        lastScaledHeight = 0
    }

    /**
     * 健壮的颜色解析：支持 #RGB / #RRGGBB / #AARRGGBB / rgb(r,g,b) / rgba(r,g,b,a)。
     * 解析失败回退为透明。
     */
    private fun parseColor(input: String?): Int {
        if (input == null) {
            return Color.TRANSPARENT
        }
        val str = input.trim()
        if (str.isEmpty()) {
            return Color.TRANSPARENT
        }
        try {
            if (str.startsWith("#")) {
                return parseHexColor(str)
            }
            val lower = str.lowercase()
            if (lower.startsWith("rgba") || lower.startsWith("rgb")) {
                return parseRgbaColor(lower)
            }
            // 兜底尝试系统解析（支持颜色名等）
            return Color.parseColor(str)
        } catch (e: Throwable) {
            console.log("[FcGlassBlurView] parseColor fail: " + input + " -> " + e.message)
            return Color.TRANSPARENT
        }
    }

    private fun parseHexColor(str: String): Int {
        val hex = str.substring(1)
        return when (hex.length) {
            3 -> {
                // #RGB -> #RRGGBB
                val r = hex.substring(0, 1).repeat(2)
                val g = hex.substring(1, 2).repeat(2)
                val b = hex.substring(2, 3).repeat(2)
                Color.parseColor("#$r$g$b")
            }
            6 -> Color.parseColor("#$hex")               // #RRGGBB
            8 -> Color.parseColor("#$hex")               // #AARRGGBB
            else -> Color.TRANSPARENT
        }
    }

    private fun parseRgbaColor(lower: String): Int {
        val start = lower.indexOf('(')
        val end = lower.indexOf(')')
        if (start < 0 || end < 0 || end <= start) {
            return Color.TRANSPARENT
        }
        val body = lower.substring(start + 1, end)
        val parts = body.split(",")
        if (parts.size < 3) {
            return Color.TRANSPARENT
        }
        val r = clampInt(parts[0].trim().toFloatOrNull()?.toInt() ?: 0, 0, 255)
        val g = clampInt(parts[1].trim().toFloatOrNull()?.toInt() ?: 0, 0, 255)
        val b = clampInt(parts[2].trim().toFloatOrNull()?.toInt() ?: 0, 0, 255)
        val a = if (parts.size >= 4) {
            val af = parts[3].trim().toFloatOrNull() ?: 1f
            clampInt(Math.round(af * 255f), 0, 255)
        } else {
            255
        }
        return Color.argb(a, r, g, b)
    }

    private fun clampInt(v: Int, min: Int, max: Int): Int {
        if (v < min) return min
        if (v > max) return max
        return v
    }
}
