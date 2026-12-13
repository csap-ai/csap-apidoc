// 轻量折线图(不引入图表库):一根纵轴、2px 线、悬停十字线和提示;两条以上序列带图例。
import { useLayoutEffect, useRef, useState } from 'react';
import { theme, Typography } from 'antd';
import { useThemeMode } from '@/theme';

export interface Series {
  name: string;
  /** null = 这个时间点没有数据,线断开 */
  values: (number | null)[];
}

/** 分类色板的前两个槽位,亮 / 暗各自校验过对比度与色觉区分 */
const COLORS = { light: ['#2a78d6', '#eb6834'], dark: ['#3987e5', '#d95926'] };

const H = 180;
const PAD = { left: 52, right: 12, top: 10, bottom: 24 };

/** 取 1 / 2 / 5 × 10^n 的刻度上限 */
export function niceMax(v: number): number {
  if (!(v > 0)) return 1;
  const base = 10 ** Math.floor(Math.log10(v));
  return [1, 2, 5, 10].map((m) => m * base).find((m) => m >= v)!;
}

export const fmtNum = (v: number) => (v >= 10000 ? `${+(v / 1000).toFixed(1)}k` : String(+v.toFixed(v < 10 ? 2 : 1)));

export default function LineChart({ title, times, series, formatTime }: {
  title: string;
  times: number[];
  series: Series[];
  formatTime: (at: number) => string;
}) {
  const { token } = theme.useToken();
  const { mode } = useThemeMode();
  const colors = COLORS[mode];
  const box = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(600);
  const [hover, setHover] = useState<number | null>(null);

  useLayoutEffect(() => {
    const el = box.current;
    if (!el) return;
    const measure = () => setWidth(el.clientWidth || 600);
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  const max = niceMax(Math.max(0, ...series.flatMap((s) => s.values.map((v) => v ?? 0))));
  const iw = Math.max(1, width - PAD.left - PAD.right);
  const ih = H - PAD.top - PAD.bottom;
  const x = (i: number) => PAD.left + (times.length < 2 ? iw / 2 : (i / (times.length - 1)) * iw);
  const y = (v: number) => PAD.top + ih - (v / max) * ih;

  const path = (values: (number | null)[]) => {
    let d = '';
    let pen = false;
    values.forEach((v, i) => {
      if (v == null) { pen = false; return; }
      d += `${pen ? 'L' : 'M'}${x(i).toFixed(1)},${y(v).toFixed(1)}`;
      pen = true;
    });
    return d;
  };
  // 孤立的点(前后都没有数据)画成圆点,否则看不见
  const lonely = (values: (number | null)[], i: number) => values[i] != null && values[i - 1] == null && values[i + 1] == null;

  const onMove = (e: React.MouseEvent<SVGSVGElement>) => {
    const px = e.clientX - e.currentTarget.getBoundingClientRect().left;
    const i = times.length < 2 ? 0 : Math.round(((px - PAD.left) / iw) * (times.length - 1));
    setHover(Math.max(0, Math.min(times.length - 1, i)));
  };

  return (
    <figure style={{ margin: 0 }} data-testid={`chart-${title}`}>
      <figcaption style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8, marginBottom: 4 }}>
        <Typography.Text strong>{title}</Typography.Text>
        {series.length > 1 && (
          <span style={{ display: 'flex', gap: 12 }}>
            {series.map((s, i) => (
              <span key={s.name} style={{ color: token.colorTextSecondary, fontSize: 12 }}>
                <span style={{ display: 'inline-block', width: 12, height: 2, background: colors[i], marginRight: 4, verticalAlign: 'middle' }} />
                {s.name}
              </span>
            ))}
          </span>
        )}
      </figcaption>
      <div ref={box} style={{ position: 'relative' }}>
        <svg width="100%" height={H} role="img" aria-label={title} onMouseMove={onMove} onMouseLeave={() => setHover(null)}>
          {[0, 0.5, 1].map((f) => (
            <g key={f}>
              <line x1={PAD.left} x2={width - PAD.right} y1={y(max * f)} y2={y(max * f)} stroke={token.colorBorderSecondary} />
              <text x={PAD.left - 6} y={y(max * f) + 4} textAnchor="end" fontSize={11} fill={token.colorTextTertiary}>{fmtNum(max * f)}</text>
            </g>
          ))}
          {times.length > 0 && (times.length === 1 ? [0] : [0, times.length - 1]).map((i) => (
            <text key={i} x={x(i)} y={H - 6} textAnchor={times.length === 1 ? 'middle' : i === 0 ? 'start' : 'end'} fontSize={11} fill={token.colorTextTertiary}>{formatTime(times[i])}</text>
          ))}
          {series.map((s, k) => (
            <g key={s.name}>
              <path d={path(s.values)} fill="none" stroke={colors[k]} strokeWidth={2} strokeLinejoin="round" strokeLinecap="round" />
              {s.values.map((v, i) => (lonely(s.values, i) ? <circle key={i} cx={x(i)} cy={y(v!)} r={4} fill={colors[k]} /> : null))}
            </g>
          ))}
          {hover != null && times.length > 0 && (
            <g>
              <line x1={x(hover)} x2={x(hover)} y1={PAD.top} y2={PAD.top + ih} stroke={token.colorTextQuaternary} />
              {series.map((s, k) => (s.values[hover] == null ? null : <circle key={s.name} cx={x(hover)} cy={y(s.values[hover]!)} r={4} fill={colors[k]} stroke={token.colorBgContainer} strokeWidth={2} />))}
            </g>
          )}
        </svg>
        {hover != null && times.length > 0 && (
          <div style={{ position: 'absolute', top: 0, left: Math.min(Math.max(x(hover) + 8, 0), Math.max(0, width - 170)), pointerEvents: 'none', background: token.colorBgElevated, boxShadow: token.boxShadowSecondary, borderRadius: 6, padding: '6px 10px', fontSize: 12, width: 160 }}>
            <div style={{ color: token.colorTextSecondary }}>{formatTime(times[hover])}</div>
            {series.map((s, k) => (
              <div key={s.name}>
                <span style={{ display: 'inline-block', width: 8, height: 8, borderRadius: 4, background: colors[k], marginRight: 6 }} />
                {series.length > 1 ? `${s.name} ` : ''}{s.values[hover] == null ? '-' : fmtNum(s.values[hover]!)}
              </div>
            ))}
          </div>
        )}
      </div>
    </figure>
  );
}
