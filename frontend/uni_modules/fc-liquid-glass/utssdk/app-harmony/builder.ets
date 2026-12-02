// 鸿蒙端使用 ohpm 三方库 com.hm.appleui.hw (AppleUI LiquidGlass) 实现真液态玻璃效果
// 支持：边缘折射、色散、背景模糊、玻璃扭曲
// 平台差异：AppleUI 不支持 tintColor/overlayColor 着色层参数，这些配置在鸿蒙端被忽略
import { AppleUI } from 'com.hm.appleui.hw'

/**
 * 将 cornerRadius (vp) 转换为 AppleUI 的 Circle 百分比字符串
 * Circle 定义：'100%' = 最大圆角（胶囊），'0%' = 直角矩形
 * 计算逻辑：百分比 = (cornerRadius / (min(width, height) / 2)) * 100%
 */
function getCirclePercent(cornerRadius: number, width: number, height: number): string {
  const minHalf = Math.min(width, height) / 2
  const percent = Math.min((cornerRadius / minHalf) * 100, 100) // 限制最大 100%
  return `${percent.toFixed(0)}%`
}

@Builder
export function buildLiquidGlass(params: ESObject) {
  AppleUI({
    Width: params.width,
    Height: params.height,
    Circle: getCirclePercent(params.cornerRadius, params.width, params.height),
    Blur: params.blur,
    NeoStrength: params.dispersion,
    ProUI: false,
    Vibrate: false
  })
}
