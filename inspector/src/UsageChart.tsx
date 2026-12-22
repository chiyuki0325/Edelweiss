import { area, curveMonotoneX, line } from 'd3-shape'
import { useLayoutEffect, useRef, useState, type PointerEvent } from 'react'
import { num } from './protocol'
import { Block, Empty } from './ui'
import type { Bucket, Report } from './usage'

const series = [
  { key: 'input', name: '输入', color: 'var(--usage-input)' },
  { key: 'output', name: '输出', color: 'var(--usage-output)' },
] as const

type Series = (typeof series)[number]['key']
type Point = { start: number; input: number; output: number }

function aggregate(data: Report, rows: Bucket[]) {
  const span = data.end - data.start <= 86400 ? 3600 : 86400
  const points: Point[] = Array.from({ length: (data.end - data.start) / span }, (_, i) => ({
    start: data.start + i * span,
    input: 0,
    output: 0,
  }))
  for (const row of rows) {
    const point = points[Math.floor((row.hour - data.start) / span)]
    if (!point) continue
    point.input += row.inputTokens
    point.output += row.outputTokens
  }
  return { points, span }
}

function tickStep(peak: number) {
  const step = Math.max(1, Math.ceil(peak / 4))
  const base = 10 ** Math.floor(Math.log10(step))
  return Math.ceil(([1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10].find((n) => n * base >= step) ?? 10) * base)
}

const compact = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 2 })
const date = new Intl.DateTimeFormat('zh-CN', { month: 'numeric', day: 'numeric' })
const clock = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
const stamp = (s: number) => date.format(s * 1000) + ' ' + clock.format(s * 1000)

export function UsageChart({ data, rows }: { data: Report; rows: Bucket[] }) {
  const container = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(0)
  const [hover, setHover] = useState<number>()
  const [hidden, hide] = useState<Series>()
  const { points, span } = aggregate(data, rows)
  useLayoutEffect(() => {
    const host = container.current
    if (!host) return
    const observer = new ResizeObserver(([entry]) => setWidth(entry.contentRect.width))
    observer.observe(host)
    return () => observer.disconnect()
  }, [])
  const output = (p: Point) => (hidden === 'output' ? 0 : p.output)
  const top = (p: Point) => output(p) + (hidden === 'input' ? 0 : p.input)
  const step = tickStep(Math.max(...points.map(top)))
  const height = width < 540 ? 175 : 222
  const left = 52,
    right = Math.max(width - 25, left + 1)
  const x = (i: number) => left + ((right - left) * i) / (points.length - 1)
  const y = (value: number) => height * (1 - value / (4 * step))
  const ticks = Math.min(points.length, Math.max(2, Math.min(8, Math.floor((right - left) / 76) + 1)))
  const cursorIndex = Math.min(hover ?? points.length - 1, points.length - 1)
  const cursor = x(cursorIndex)
  const activeIndex = Math.round(cursorIndex)
  const active = hover == null ? undefined : points[activeIndex]
  function inspect(event: PointerEvent<SVGSVGElement>) {
    const at = event.clientX - event.currentTarget.getBoundingClientRect().left
    const ratio = Math.max(0, Math.min(1, (at - left) / (right - left)))
    setHover(ratio * (points.length - 1))
  }
  const legend = (
    <div className="chart-key">
      {series.map((s) => (
        <button
          key={s.key}
          aria-pressed={hidden !== s.key}
          onClick={() => hide(hidden === s.key ? undefined : s.key)}
        >
          <i style={{ background: s.color }} />
          {s.name}
        </button>
      ))}
    </div>
  )
  return (
    <Block name="Token 用量" action={legend}>
      <div className="usage-chart" ref={container}>
        {!rows.length ? (
          <Empty>所选时间内暂无用量</Empty>
        ) : (
          width > 0 && (
            <>
              <svg
                width="100%"
                height={height + 50}
                role="slider"
                tabIndex={0}
                aria-label="各时段 Token 用量"
                aria-valuemin={0}
                aria-valuemax={points.length - 1}
                aria-valuenow={activeIndex}
                aria-valuetext={describe(active ?? points.at(-1)!)}
                onPointerMove={inspect}
                onPointerDown={inspect}
                onPointerLeave={(e) => {
                  if (e.pointerType !== 'touch') setHover(undefined)
                }}
                onBlur={() => setHover(undefined)}
                onKeyDown={(e) => {
                  const i = activeIndex
                  switch (e.key) {
                    case 'ArrowLeft':
                      setHover(Math.max(0, i - 1))
                      break
                    case 'ArrowRight':
                      setHover(Math.min(points.length - 1, i + 1))
                      break
                    case 'Home':
                      setHover(0)
                      break
                    case 'End':
                      setHover(points.length - 1)
                      break
                    case 'Escape':
                      setHover(undefined)
                      break
                    default:
                      return
                  }
                  e.preventDefault()
                }}
              >
                <g transform="translate(0,18)">
                  {[0, 1, 2, 3, 4].map((i) => (
                    <g key={i} transform={'translate(0,' + y(step * i) + ')'}>
                      <line
                        x1={left}
                        x2={right}
                        stroke={i ? 'var(--line)' : 'var(--connector)'}
                        strokeDasharray={i ? '3 4' : undefined}
                      />
                      <text x={left - 10} y={4} textAnchor="end">
                        {compact.format(i * step)}
                      </text>
                    </g>
                  ))}
                  {Array.from({ length: ticks }, (_, j) => {
                    const i = Math.round((j * (points.length - 1)) / (ticks - 1))
                    return (
                      <text key={i} textAnchor="middle" x={x(i)} y={height + 22}>
                        {(span === 3600 ? clock : date).format(points[i].start * 1000)}
                      </text>
                    )
                  })}
                  {series
                    .filter((s) => s.key !== hidden)
                    .map((s) => {
                      const upper = s.key === 'input' ? top : output
                      const lower = s.key === 'input' ? output : () => 0
                      const boundary = (p: Point) => y(upper(p))
                      const position = (_: Point, i: number) => x(i)
                      return (
                        <g key={s.key}>
                          <path
                            fill={s.color}
                            fillOpacity={0.42}
                            d={
                              area<Point>()
                                .x(position)
                                .y0((p) => y(lower(p)))
                                .y1(boundary)
                                .curve(curveMonotoneX)(points) ?? ''
                            }
                          />
                          <path
                            stroke={s.color}
                            strokeWidth={2}
                            fill="none"
                            d={line<Point>().x(position).y(boundary).curve(curveMonotoneX)(points) ?? ''}
                          />
                          {active && (
                            <circle
                              cx={x(activeIndex)}
                              cy={boundary(active)}
                              r={4.5}
                              fill={s.color}
                              stroke="var(--surface)"
                              strokeWidth={2}
                            />
                          )}
                        </g>
                      )
                    })}
                  {active && (
                    <line x1={cursor} x2={cursor} y2={height} stroke="var(--muted)" strokeDasharray="3 3" />
                  )}
                </g>
              </svg>
              {active && (
                <div
                  className="usage-tip floating"
                  style={{
                    left: Math.min(
                      Math.max(0, width - 212),
                      Math.max(0, cursor + (cursor > width / 2 ? -225 : 14)),
                    ),
                  }}
                >
                  <small>
                    {stamp(active.start)} –{' '}
                    {span === 3600 ? clock.format((active.start + span) * 1000) : stamp(active.start + span)}
                  </small>
                  {series
                    .filter((s) => s.key !== hidden)
                    .map((s) => (
                      <div key={s.key}>
                        <i style={{ background: s.color }} />
                        {s.name}
                        <b>{num(active[s.key])}</b>
                      </div>
                    ))}
                  {!hidden && (
                    <div>
                      合计<b>{num(top(active))}</b>
                    </div>
                  )}
                </div>
              )}
            </>
          )
        )}
      </div>
    </Block>
  )
}

function describe(point: Point) {
  return stamp(point.start) + ' 输入 ' + num(point.input) + ' 输出 ' + num(point.output)
}
