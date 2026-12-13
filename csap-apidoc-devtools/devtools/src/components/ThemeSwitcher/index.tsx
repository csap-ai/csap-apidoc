import { Button, Dropdown, type MenuProps } from 'antd'
import { BulbFilled, BulbOutlined, DesktopOutlined } from '@ant-design/icons'
import { THEME_MODES, type ThemeMode } from '@/theme/themeMode'
import { useTheme } from '@/theme/ThemeContext'

const ICONS: Record<ThemeMode, React.ReactNode> = {
  light: <BulbOutlined />,
  dark: <BulbFilled />,
  system: <DesktopOutlined />,
}

// 文案与文档页一致
const LABELS: Record<ThemeMode, string> = {
  light: '亮色',
  dark: '暗色',
  system: '跟随系统',
}

interface ThemeSwitcherProps {
  className?: string
}

const ThemeSwitcher: React.FC<ThemeSwitcherProps> = ({ className }) => {
  const { mode, setMode } = useTheme()

  const items: MenuProps['items'] = THEME_MODES.map(m => ({
    key: m,
    icon: ICONS[m],
    label: LABELS[m],
    onClick: () => setMode(m),
  }))

  return (
    <Dropdown menu={{ items, selectedKeys: [mode] }} placement="bottomRight" trigger={['click']}>
      <Button icon={ICONS[mode]} className={className} data-testid="theme-switcher" title="切换主题">
        {LABELS[mode]}
      </Button>
    </Dropdown>
  )
}

export default ThemeSwitcher
