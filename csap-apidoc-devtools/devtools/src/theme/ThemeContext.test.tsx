// @vitest-environment jsdom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { theme as antd } from 'antd'
import ThemeSwitcher from '@/components/ThemeSwitcher'
import { ThemeProvider } from './ThemeContext'
import { THEME_STORAGE_KEY } from './themeMode'

let systemDark = false
const listeners = new Set<(e: { matches: boolean }) => void>()

function setSystemDark(dark: boolean) {
  systemDark = dark
  act(() => listeners.forEach(l => l({ matches: dark })))
}

beforeEach(() => {
  systemDark = false
  listeners.clear()
  window.localStorage.clear()
  document.documentElement.removeAttribute('data-theme')
  Object.defineProperty(window, 'matchMedia', {
    configurable: true,
    value: (query: string) => ({
      media: query,
      get matches() {
        return query.includes('prefers-color-scheme') && systemDark
      },
      addEventListener: (_: string, l: any) => listeners.add(l),
      removeEventListener: (_: string, l: any) => listeners.delete(l),
      addListener: () => {},
      removeListener: () => {},
    }),
  })
})

afterEach(cleanup)

/** 读出 antd 实际拿到的底色,确认算法跟着切了 */
function Probe() {
  const { token } = antd.useToken()
  return <span data-testid="bg">{token.colorBgContainer}</span>
}

const mount = () =>
  render(
    <ThemeProvider>
      <ThemeSwitcher />
      <Probe />
    </ThemeProvider>,
  )

const attr = () => document.documentElement.getAttribute('data-theme')
const bg = () => screen.getByTestId('bg').textContent

async function choose(label: string) {
  fireEvent.click(screen.getByTestId('theme-switcher'))
  const item = await screen.findByRole('menuitem', { name: new RegExp(label) })
  fireEvent.click(item)
}

describe('DevTools 主题', () => {
  it('默认跟随系统,系统变化时立即切换', () => {
    mount()
    expect(attr()).toBe('light')
    expect(bg()).toBe('#ffffff')
    setSystemDark(true)
    expect(attr()).toBe('dark')
    expect(bg()).toBe('#1f1f1f')
    setSystemDark(false)
    expect(attr()).toBe('light')
  })

  it('手动选择写入本地,重新打开仍然生效,且不再跟随系统', async () => {
    const first = mount()
    await choose('暗色')
    await waitFor(() => expect(attr()).toBe('dark'))
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark')
    first.unmount()

    document.documentElement.removeAttribute('data-theme')
    mount()
    expect(attr()).toBe('dark')
    setSystemDark(true)
    setSystemDark(false)
    expect(attr()).toBe('dark')
  })

  it('选回跟随系统后重新跟随', async () => {
    window.localStorage.setItem(THEME_STORAGE_KEY, 'light')
    systemDark = true
    mount()
    expect(attr()).toBe('light')
    await choose('跟随系统')
    await waitFor(() => expect(attr()).toBe('dark'))
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('system')
  })

  it('另一个标签页(如文档页)改了主题,这里同步', () => {
    mount()
    window.localStorage.setItem(THEME_STORAGE_KEY, 'dark')
    act(() => {
      window.dispatchEvent(new StorageEvent('storage', { key: THEME_STORAGE_KEY }))
    })
    expect(attr()).toBe('dark')
  })
})
