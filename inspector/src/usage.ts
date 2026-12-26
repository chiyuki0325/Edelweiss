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

export function mergeUsage(previous: Report | undefined, update: Report | { changedBuckets: Bucket[] }): Report {
  if ('buckets' in update) return update
  if (!previous) throw Error('缺少模型用量初始数据')
  const key = (b: Bucket) => JSON.stringify([b.hour, b.chatId, b.modelKey])
  const buckets = new Map(previous.buckets.map((b) => [key(b), b]))
  for (const b of update.changedBuckets) buckets.set(key(b), b)
  return { ...previous, buckets: [...buckets.values()] }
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
