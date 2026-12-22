import { useEffect, useState } from 'react'

export interface Sandbox {
  id: string
  type: string
  hostname: string | null
  chats: string[]
  scratchpads: string[]
}

const labels: Record<string, string> = {
  local: '本机',
  docker: 'Docker',
  lxc: 'LXC',
  ssh: 'SSH',
  podman: 'Podman',
  kubernetes: 'Kubernetes',
  custom: '自定义',
}
export const sandboxType = (sandbox: Sandbox) => labels[sandbox.type] ?? sandbox.type
export const sandboxName = (sandbox: Sandbox) => sandboxType(sandbox) + ' ' + sandbox.id

export function bytes(n: number) {
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB']
  let index = 0
  while (n >= 1024 && index < units.length - 1) {
    index++
    n /= 1024
  }
  return Number(n.toFixed(1)).toLocaleString() + ' ' + units[index]
}

export function useRead<T>(path?: string, interval?: number) {
  const [state, setState] = useState<{ path: string; data?: T; error?: string; at: number }>()
  const [refresh, reload] = useState(0)
  useEffect(() => {
    if (!path) return
    const controller = new AbortController()
    let timer = 0
    async function load(url: string) {
      try {
        const res = await fetch(url, { signal: controller.signal })
        if (res.status === 401) window.dispatchEvent(new Event('inspector-disconnected'))
        if (!res.ok) throw Error('读取失败 HTTP ' + res.status)
        const data = await res.json()
        if (data.error) throw Error(data.error)
        if (!controller.signal.aborted) setState({ path: url, data, at: Date.now() })
      } catch (e) {
        if (!controller.signal.aborted) setState({ path: url, error: (e as Error).message, at: Date.now() })
      } finally {
        if (interval && !controller.signal.aborted) timer = window.setTimeout(() => load(url), interval)
      }
    }
    load(path)
    return () => {
      controller.abort()
      window.clearTimeout(timer)
    }
  }, [path, refresh, interval])
  return { ...(state?.path === path ? state : undefined), reload: () => reload((i) => i + 1) }
}
