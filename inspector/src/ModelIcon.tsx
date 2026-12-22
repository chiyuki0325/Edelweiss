import { CubeRegular } from '@fluentui/react-icons'

const marks = [
  {
    name: 'DeepSeek',
    match: /deepseek/i,
    drawing: (
      <>
        <path d="M17.35 10.6C14.8 9.7 13.8 7.28 11.8 6.4c-.24-.83.1-1.42.88-2.1-1.6-.02-2.73.43-3.86 1C4.66 4.76 1.7 7.16 1.7 11.14c0 6.77 7.11 11.29 13.04 7.26 1.4.54 2.86.63 4.09.28l-2.3-1.35a10.6 10.6 0 0 0 3.02-7.89c2.13-.41 3.04-2.15 2.95-4.23-1.29 1.26-2.43.17-3.88 1.63-.39-1.9-2.06-1.64-2.8-3.48-.8 2.36-.24 4.36 1.97 5.55Z" />
        <path d="M1.8 10.22c6.7-1.26 8.1 6.56 12.94 8.18M6 18.38q2.75 1.19 2.22-1.56l2.62 1.73" />
        <circle cx="13.6" cy="11.65" r=".93" fill="currentColor" stroke="none" />
      </>
    ),
  },
  {
    name: 'Gemini',
    match: /gemini/i,
    drawing: (
      <path d="M12 2c1.22 5.72 4.28 8.78 10 10-5.72 1.22-8.78 4.28-10 10C10.78 16.28 7.72 13.22 2 12 7.72 10.78 10.78 7.72 12 2Z" />
    ),
  },
  {
    name: 'Claude',
    match: /claude|opus|sonnet|haiku|fable/i,
    drawing: (
      <path
        strokeWidth="1.75"
        d="M12 12 9 2m3 10 1.33-9.35M12 12l6.38-7.46M12 12l9.8-1.6M12 12l8.82 2.2M12 12l7.2 5.86M12 12l4.05 8.45M12 12l-1.2 10M12 12l-6 8.3M12 12l-8.75 4.72M12 12 2 11.4m10 .6L3.7 6.42M12 12 5.99 3.5"
      />
    ),
  },
  {
    name: 'GPT',
    match: /gpt/i,
    drawing: [0, 60, 120, 180, 240, 300].map((angle) => (
      <path key={angle} transform={`rotate(${angle} 12 12)`} d="M9 13.73V6.8l4.25-2.45a4.8 4.8 0 0 1 7.03 5.5" />
    )),
  },
  {
    name: 'Kimi',
    match: /kimi/i,
    drawing: (
      <>
        <path strokeWidth="1.8" d="M4.5 4v16m0-5.25L15.4 4.1M9 10.4l5.6 5.6a6.3 6.3 0 0 0 4.6 1.8" />
        <path d="M18 6V4.4a1.6 1.6 0 1 1 1.6 1.6Z" />
      </>
    ),
  },
  {
    name: 'MiMo',
    match: /mimo/i,
    drawing: (
      <path d="M3 10V6.5M3 2.5l3.75 3.75L10.5 2.5V10M17.25 2.5V10M3 21.5V18M3 14l3.75 3.75L10.5 14v7.5M15.8 14.3A3.75 3.75 0 0 1 20.7 19.2M18.7 21.2A3.75 3.75 0 0 1 13.8 16.3" />
    ),
  },
  {
    name: 'MiniMax',
    match: /minimax/i,
    drawing: (
      <path
        strokeWidth="1.35"
        d="M2 11v1.5a1.25 1.25 0 0 0 2.5 0V8.6a1.25 1.25 0 0 1 2.5 0v8.5a1.25 1.25 0 0 0 2.5 0v-12a1.25 1.25 0 0 1 2.5 0v13.8a1.25 1.25 0 0 0 2.5 0V5.1a1.25 1.25 0 0 1 2.5 0v9.7a1.25 1.25 0 0 0 2.5 0v-5a1.25 1.25 0 0 1 2.5 0V14"
      />
    ),
  },
  {
    name: 'GLM',
    match: /glm/i,
    drawing: <path d="M3 5.5h7m4 0h7l-10.9 13h-7ZM14 18.5h7" />,
  },
]

export function ModelIcon({ name }: { name: string }) {
  const mark = marks.find(({ match }) => match.test(name))
  if (!mark) return <CubeRegular aria-hidden />
  return (
    <svg
      aria-hidden
      width="1em"
      height="1em"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.5"
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      <title>{mark.name}</title>
      {mark.drawing}
    </svg>
  )
}
