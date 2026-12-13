import { ConfigProvider, theme as antd, type ThemeConfig } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import { THEME_ATTRIBUTE, type ResolvedTheme } from './themeMode'

const LIGHT: ThemeConfig = { algorithm: antd.defaultAlgorithm }

// 背景色与 styles/theme.scss 的 --csap-bg-* 对齐;链接、选中项用更亮的蓝,深色底上对比度才够。
const DARK: ThemeConfig = {
  algorithm: antd.darkAlgorithm,
  token: {
    colorBgLayout: '#141414',
    colorBgContainer: '#1f1f1f',
    colorBgElevated: '#262626',
    colorLink: '#69b1ff',
    colorLinkHover: '#91caff',
    // 默认 0.45 在 #1f1f1f 上是 4.4:1,略低于 4.5
    colorTextTertiary: 'rgba(255, 255, 255, 0.55)',
    colorTextDescription: 'rgba(255, 255, 255, 0.55)',
  },
  components: {
    Menu: { darkItemBg: '#1f1f1f', darkSubMenuItemBg: '#141414', darkPopupBg: '#1f1f1f' },
    Pagination: { colorPrimary: '#69b1ff', colorPrimaryHover: '#91caff' },
    Tabs: { itemSelectedColor: '#69b1ff', itemHoverColor: '#91caff' },
  },
}

export function antdTheme(theme: ResolvedTheme): ThemeConfig {
  return theme === 'dark' ? DARK : LIGHT
}

/**
 * Modal.confirm / message 这类静态方法另起渲染根,拿不到外层 ConfigProvider,
 * 这里按 <html data-theme> 给它们套同样的主题。
 */
export function installStaticThemeHolder(): void {
  ConfigProvider.config({
    holderRender: children => {
      const current = document.documentElement.getAttribute(THEME_ATTRIBUTE)
      return (
        <ConfigProvider locale={zhCN} theme={antdTheme(current === 'dark' ? 'dark' : 'light')}>
          {children}
        </ConfigProvider>
      )
    },
  })
}
