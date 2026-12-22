import { useEffect, useState, type ReactNode } from 'react'
import { EyeOffRegular, EyeRegular, SignOutRegular } from '@fluentui/react-icons'
import { Action, Button, Input, Spinner } from './ui'

export interface Session {
  admin: boolean
  chatId: string | null
  expiresAt: number | null
}

async function exchange(credentials?: { password: string } | { ticket: string }) {
  const response = await fetch(
    'api/session',
    credentials && {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(credentials),
    },
  )
  if (response.status === 401) return null
  if (!response.ok) throw Error('无法验证身份 HTTP ' + response.status)
  return (await response.json()) as Session
}

export function SessionGate({ children }: { children: (session: Session) => ReactNode }) {
  const [session, setSession] = useState<Session | null>()
  const [error, setError] = useState('')
  const [show, reveal] = useState(false)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    const ticket = new URLSearchParams(location.hash.slice(1)).get('inspect')
    if (ticket) history.replaceState(null, '', location.pathname + location.search)
    exchange(ticket ? { ticket } : undefined)
      .then((viewer) => {
        if (ticket) {
          if (!viewer) setError('此链接已失效或已使用，请重新发送 /inspect。')
          else {
            const url = new URL(location.href)
            url.searchParams.set('node', 'chat:' + viewer.chatId)
            history.replaceState(null, '', url)
          }
        }
        setSession(viewer)
      })
      .catch((e) => {
        setError(e.message)
        setSession(null)
      })
  }, [])

  useEffect(() => {
    if (!session) return
    const timer = session.expiresAt == null
      ? undefined
      : window.setTimeout(() => location.reload(), Math.max(0, session.expiresAt - Date.now()))
    const check = () =>
      exchange()
        .then((current) => {
          if (!current || current.chatId !== session.chatId || current.expiresAt !== session.expiresAt)
            location.reload()
        })
        .catch(() => {})
    const followLink = () => {
      if (location.hash.startsWith('#inspect=')) location.reload()
    }
    window.addEventListener('hashchange', followLink)
    window.addEventListener('focus', check)
    window.addEventListener('inspector-disconnected', check)
    return () => {
      clearTimeout(timer)
      window.removeEventListener('hashchange', followLink)
      window.removeEventListener('focus', check)
      window.removeEventListener('inspector-disconnected', check)
    }
  }, [session])

  if (session) return children(session)
  return (
    <div className="login-page">
      {session === undefined ? (
        <Spinner label="正在验证身份" />
      ) : (
        <form
          className="login-form"
          onSubmit={async (e) => {
            e.preventDefault()
            if (busy) return
            const password = String(new FormData(e.currentTarget).get('password') || '')
            setBusy(true)
            setError('')
            try {
              const viewer = await exchange({ password })
              if (viewer) setSession(viewer)
              else setError('密码错误或尝试过于频繁，请稍后重试。')
            } catch (e) {
              setError((e as Error).message)
            } finally {
              setBusy(false)
            }
          }}
        >
          <div className="brand">
            <img src="./edelweiss.svg" alt="" />
            <strong>Edelweiss</strong>
            <span>Inspector</span>
          </div>
          <h2>管理员登录</h2>
          <label htmlFor="inspector-password">密码</label>
          <Input
            id="inspector-password"
            name="password"
            type={show ? 'text' : 'password'}
            required
            autoFocus
            autoComplete="current-password"
            disabled={busy}
            contentAfter={
              <Button
                type="button"
                appearance="subtle"
                size="small"
                aria-label={show ? '隐藏密码' : '显示密码'}
                icon={show ? <EyeOffRegular /> : <EyeRegular />}
                onClick={() => reveal(!show)}
              />
            }
          />
          {error && <span role="alert">{error}</span>}
          <Button type="submit" disabled={busy} appearance="primary">
            {busy ? '登录中' : '登录'}
          </Button>
        </form>
      )}
    </div>
  )
}

export function SignOut() {
  return (
    <Action
      icon={<SignOutRegular />}
      label="退出登录"
      onClick={async () => {
        const response = await fetch('api/session', { method: 'DELETE' })
        if (response.ok || response.status === 401) location.replace(location.pathname)
      }}
    />
  )
}
