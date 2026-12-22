export interface Counts {
  calls: number
  failures: number
  retries: number
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number
  cacheMeasuredInputTokens: number
  cacheMeasuredCalls: number
}
export type Bucket = Counts & { modelKey: string; chatId: string; hour: number }
export interface Report {
  start: number
  end: number
  models: Record<string, { name: string; format: string; contextWindowTokens: number }>
  buckets: Bucket[]
}

export function total(rows: Counts[]) {
  const sum: Counts = {
    calls: 0,
    failures: 0,
    retries: 0,
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheMeasuredInputTokens: 0,
    cacheMeasuredCalls: 0,
  }
  for (const row of rows) {
    for (const k of Object.keys(sum) as (keyof Counts)[]) sum[k] += row[k]
  }
  return sum
}
