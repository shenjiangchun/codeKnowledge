/**
 * 评论框里的 @ 提及（v7 试用 P14）。
 *
 * 后端按 `@([a-zA-Z0-9_]{2,32})` 找被提及的人并发通知，匹配的是**用户名**，
 * 所以候选里显示「赵雷（zhaolei）」，插进正文的是 `@zhaolei `——姓名只给人看。
 * 纯函数，输入框组件只负责光标和键盘。
 */

/** 光标前紧挨着的那个还没写完的 @ 词：start 是 @ 后面第一个字符的位置 */
export interface MentionQuery {
  start: number
  query: string
}

const TAIL = /(^|[^a-zA-Z0-9_])@([a-zA-Z0-9_]*)$/

/** 光标停在 caret 时，光标前面是不是正在写一个 @：是就给出它的起点和已输入的部分。 */
export function mentionAt(text: string, caret: number): MentionQuery | null {
  if (caret < 0 || caret > text.length) return null
  const m = TAIL.exec(text.slice(0, caret))
  if (!m) return null
  const word = m[2]
  return { start: caret - word.length, query: word }
}

/** 选了一个人：把 @ 后面已输入的部分换成用户名，后面隔一个空格（原本就有空格就不重复加）；返回新正文和新光标。 */
export function applyMention(text: string, caret: number, at: MentionQuery, username: string): { text: string; caret: number } {
  const after = text.slice(caret)
  // 后面本来就隔着空格 / 换行的不再多加；到行尾了补一个空格，方便接着写
  const sep = /^\s/.test(after) ? '' : ' '
  const next = `${text.slice(0, at.start)}${username}${sep}${after}`
  return { text: next, caret: at.start + username.length + sep.length }
}

/** 候选：姓名或用户名包含关键字的（不区分大小写）；关键字为空时按原顺序取前 limit 个。 */
export function filterMentionCandidates<T extends { username: string; displayName?: string | null }>(
  people: T[], query: string, limit = 8,
): T[] {
  const q = query.trim().toLowerCase()
  const hit = q
    ? people.filter(p => p.username.toLowerCase().includes(q) || (p.displayName ?? '').toLowerCase().includes(q))
    : people
  return hit.slice(0, limit)
}

/** 正文里 @ 到的用户名（去重）：用来把被提及者的姓名一次查齐做预览。 */
export function mentionedUsernames(text: string): string[] {
  const out = new Set<string>()
  for (const m of text.matchAll(/(?:^|[^a-zA-Z0-9_])@([a-zA-Z0-9_]{2,32})/g)) out.add(m[1])
  return [...out]
}
