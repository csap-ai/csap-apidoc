import fs from 'node:fs'
import path from 'node:path'
import { describe, it, expect } from 'vitest'

const here = (p: string) => path.resolve(__dirname, p)
const read = (p: string) => fs.readFileSync(here(p), 'utf8')
const ui = '../../../../csap-apidoc-ui'

// DevTools 和文档页是两个独立工程,共享部分靠复制;这里保证两边不走样。
describe('与文档页保持一致', () => {
  it('themeMode.ts 逐字相同(本地键、取值、切换逻辑)', () => {
    expect(read('themeMode.ts')).toBe(read(`${ui}/src/theme/themeMode.ts`))
  })

  it('共享的 CSS 变量与 theme.less 相同', () => {
    const less = read(`${ui}/src/styles/theme.less`)
    const expected = less.slice(less.indexOf(':root {'), less.indexOf('html,\nbody {')).trim()
    const scss = read('../styles/theme.scss')
    const actual = scss.split('/* ---- shared:start ---- */')[1].split('/* ---- shared:end ---- */')[0].trim()
    expect(actual).toBe(expected)
  })
})

describe('样式里用到的变量都有定义', () => {
  const files: string[] = []
  const walk = (dir: string) => {
    for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, e.name)
      if (e.isDirectory()) walk(p)
      else if (/\.(tsx?|scss)$/.test(e.name) && !/\.test\./.test(e.name)) files.push(p)
    }
  }
  walk(here('..'))
  const theme = read('../styles/theme.scss')
  const [lightBlocks, darkBlocks] = [/^:root \{([\s\S]*?)^\}/gm, /^html\[data-theme='dark'\] \{([\s\S]*?)^\}/gm]
    .map(re => new Set([...theme.matchAll(re)].flatMap(m => [...m[1].matchAll(/(--[\w-]+):/g)].map(x => x[1]))))

  it('var(--csap-*) / var(--dt-*) 引用的名字存在', () => {
    const missing = files.flatMap(f =>
      [...fs.readFileSync(f, 'utf8').matchAll(/var\((--(?:csap|dt)-[\w-]+)/g)]
        .map(m => m[1])
        .filter(name => !lightBlocks.has(name))
        .map(name => `${path.relative(here('..'), f)}: ${name}`),
    )
    expect(missing).toEqual([])
  })

  it('DevTools 自己的变量亮暗两套都给了值', () => {
    expect([...lightBlocks].filter(n => n.startsWith('--dt-') && !darkBlocks.has(n))).toEqual([])
  })
})
