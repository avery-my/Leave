package uts.sdk.modules.fcLiquidGlass

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import io.dcloud.uts.console

/**
 * fc-liquid-glass Android 13+ 真·液态玻璃视图包装。
 *
 * com.qmdeve.liquidglass:core 是 Gradle 远程依赖，本地标准基座编译解析不到该类，
 * 因此用反射创建 LiquidGlassView。自定义基座 / 云打包 classpath 中有该类时才会生效。
 * 标准基座降级成透明 View，自定义基座才创建 LiquidGlassView。
 */
class FcLiquidGlassView(activity: Activity) {

    private val glass: ViewGroup? = createGlass(activity)

    /** 返回用于 native-view 绑定的原生 View，库不存在时为 null */
    fun getView(): View? {
        return glass
    }

    /**
     * 绑定玻璃背后的背景层。
     * 库支持多张玻璃共用同一个源（各自独立 RenderNode + 独立 PreDrawListener），
     * 因此所有玻璃都绑定页面同一个全屏背景层即可，玻璃在其上滚动时折射会跟随变化。
     * 禁止 bind 包含玻璃自身的祖先容器：会把玻璃画进采样源，形成渲染递归。
     */
    fun bindBackground(backdrop: ViewGroup?) {
        val targetView = glass ?: return
        targetView.post {
            val source = backdrop ?: findBackdrop(targetView)
            if (source != null && !isDescendant(source, targetView)) {
                console.log("[FcLiquidGlassView] bind backdrop " + source.javaClass.simpleName)
                invokeBind(targetView, source)
            } else {
                console.log("[FcLiquidGlassView] no backdrop without self, skip bind")
            }
        }
    }

    /**
     * 更新玻璃参数。
     */
    fun updateConfig(
        cornerRadius: Number,
        blurRadius: Number,
        dispersion: Number,
        tintR: Number,
        tintG: Number,
        tintB: Number,
        tintA: Number
    ) {
        val targetView = glass ?: return
        val density = targetView.resources.displayMetrics.density
        val blur = blurRadius.toFloat().coerceIn(0f, 50f)
        val dispersionValue = dispersion.toFloat().coerceIn(0f, 1f)
        val heightPx = (12f + (blur / 50f) * 38f) * density
        val offsetPx = (20f + dispersionValue * 100f) * density
        invokeFloat(targetView, "setCornerRadius", cornerRadius.toFloat() * density)
        invokeFloat(targetView, "setBlurRadius", blur)
        invokeFloat(targetView, "setDispersion", dispersionValue)
        invokeFloat(targetView, "setRefractionHeight", heightPx)
        invokeFloat(targetView, "setRefractionOffset", offsetPx)
        invokeFloat(targetView, "setTintColorRed", tintR.toFloat())
        invokeFloat(targetView, "setTintColorGreen", tintG.toFloat())
        invokeFloat(targetView, "setTintColorBlue", tintB.toFloat())
        invokeFloat(targetView, "setTintAlpha", tintA.toFloat())
    }

    fun release() {
        // LiquidGlassView 在 onDetachedFromWindow 时自行释放
    }

    private fun createGlass(activity: Activity): ViewGroup? {
        return try {
            val clazz = Class.forName("com.qmdeve.liquidglass.widget.LiquidGlassView")
            val ctor = clazz.getConstructor(android.content.Context::class.java)
            val instance = ctor.newInstance(activity)
            instance as ViewGroup
        } catch (e: Throwable) {
            console.log("[FcLiquidGlassView] LiquidGlassView unavailable: " + e.message)
            null
        }
    }

    /**
     * 沿祖先链找「绘制顺序在玻璃之前、且不包含玻璃自身」的兄弟 ViewGroup，取面积最大的一个。
     * 面积最大的即页面全屏背景层 bg-layer，能避免误选卡片间的空占位容器，
     * 也保证多张玻璃都绑定到同一个背景层。
     */
    private fun findBackdrop(self: View): ViewGroup? {
        var node: View = self
        var parent = node.parent
        var best: ViewGroup? = null
        var bestArea = 0
        while (parent is ViewGroup) {
            val group = parent
            val selfIndex = group.indexOfChild(node)
            var i = 0
            while (i < group.childCount) {
                if (i != selfIndex && (selfIndex < 0 || i < selfIndex)) {
                    val child = group.getChildAt(i)
                    if (child is ViewGroup && !isDescendant(child, self)) {
                        val area = child.width * child.height
                        if (area > bestArea) {
                            bestArea = area
                            best = child
                        }
                    }
                }
                i++
            }
            node = group
            parent = group.parent
        }
        return best
    }

    private fun isDescendant(root: View, child: View): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === root) {
                return true
            }
            val p = current.parent
            current = if (p is View) p else null
        }
        return false
    }

    private fun invokeBind(targetView: View, backdrop: ViewGroup) {
        try {
            val method = targetView.javaClass.getMethod("bind", ViewGroup::class.java)
            method.invoke(targetView, backdrop)
        } catch (e: Throwable) {
            console.log("[FcLiquidGlassView] bind failed: " + e.message)
        }
    }

    private fun invokeFloat(targetView: View, name: String, value: Float) {
        try {
            val method = targetView.javaClass.getMethod(name, Float::class.javaPrimitiveType)
            method.invoke(targetView, value)
        } catch (e: Throwable) {
            console.log("[FcLiquidGlassView] " + name + " failed: " + e.javaClass.simpleName + " " + e.message)
        }
    }
}
