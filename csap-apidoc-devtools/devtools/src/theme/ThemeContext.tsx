import React, { createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useState } from 'react'
import { ConfigProvider } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import {
  THEME_STORAGE_KEY,
  applyThemeAttribute,
  readThemeMode,
  resolveTheme,
  systemPrefersDark,
  watchSystemTheme,
  writeThemeMode,
  type ResolvedTheme,
  type ThemeMode,
} from './themeMode'
import { antdTheme, installStaticThemeHolder } from './antdTheme'

interface ThemeContextValue {
  /** 用户选的:亮 / 暗 / 跟随系统 */
  mode: ThemeMode
  /** 实际显示的 */
  theme: ResolvedTheme
  setMode: (mode: ThemeMode) => void
}

const ThemeContext = createContext<ThemeContextValue>({
  mode: 'system',
  theme: 'light',
  setMode: () => {},
})

installStaticThemeHolder()

export const ThemeProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [mode, setModeState] = useState<ThemeMode>(() => readThemeMode())
  const [systemDark, setSystemDark] = useState<boolean>(() => systemPrefersDark())

  useEffect(() => watchSystemTheme(setSystemDark), [])

  // 文档页和 DevTools 同源、共用一个本地键:另一个标签页改了主题,这里跟着变。
  useEffect(() => {
    const onStorage = (e: StorageEvent) => {
      if (e.key === THEME_STORAGE_KEY || e.key === null) setModeState(readThemeMode())
    }
    window.addEventListener('storage', onStorage)
    return () => window.removeEventListener('storage', onStorage)
  }, [])

  const theme = resolveTheme(mode, systemDark)

  useLayoutEffect(() => {
    applyThemeAttribute(theme)
  }, [theme])

  const setMode = useCallback((next: ThemeMode) => {
    setModeState(next)
    writeThemeMode(next)
  }, [])

  const value = useMemo(() => ({ mode, theme, setMode }), [mode, theme, setMode])
  return (
    <ThemeContext.Provider value={value}>
      <ConfigProvider locale={zhCN} theme={antdTheme(theme)}>
        {children}
      </ConfigProvider>
    </ThemeContext.Provider>
  )
}

export function useTheme(): ThemeContextValue {
  return useContext(ThemeContext)
}
