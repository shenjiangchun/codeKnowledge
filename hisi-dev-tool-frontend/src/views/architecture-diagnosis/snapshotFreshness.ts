/**
 * 架构诊断页：进来先给人看哪份报告（最终轮 #13，2026-12-20）。
 *
 * 以前一进页面就展示最新一条历史快照，哪怕代码已经往前走了好几个提交——看到的分数和问题是旧的，
 * 要点「刷新报告」才是实时的。现在先比一下：快照对应的提交和代码当前提交对得上（工作区也干净）才直接看快照；
 * 对不上就默认生成实时报告，快照留在「历史快照」列表里。
 */
export type SnapshotVsCode = 'current' | 'stale' | 'unknown'

export interface SnapshotCodeInput {
  /** 快照报告里记的代码提交（freshness.code_commit）；旧快照没有记 */
  snapshotCommit?: string | null
  /** 项目当前的提交（短号或全号）；读不到时为空 */
  headCommit?: string | null
  /** 工作区有没有未提交的改动；读不到时为 null */
  dirty?: boolean | null
}

function text(value: string | null | undefined): string {
  return typeof value === 'string' ? value.trim() : ''
}

/** 和项目现状页同一个规则：一边是另一边的前缀就算同一个提交（图库里可能只记了短提交号） */
export function sameCommit(a: string, b: string): boolean {
  const x = text(a)
  const y = text(b)
  return !!x && !!y && (x.startsWith(y) || y.startsWith(x))
}

/**
 * 快照和当前代码的关系：
 * - unknown：读不到当前提交（不是 git 仓库、接口没返回）——说不清，照旧展示快照；
 * - stale：有未提交的改动 / 快照没记提交 / 提交对不上——默认给实时报告；
 * - current：提交一致且工作区干净——直接看快照。
 */
export function judgeSnapshotVsCode(input: SnapshotCodeInput): SnapshotVsCode {
  const head = text(input.headCommit)
  if (!head) return 'unknown'
  if (input.dirty === true) return 'stale'
  const snapshot = text(input.snapshotCommit)
  if (!snapshot) return 'stale'
  return sameCommit(snapshot, head) ? 'current' : 'stale'
}

/** 进页面时的决策：要不要跳过快照直接生成实时报告 */
export function preferLiveReport(input: SnapshotCodeInput): boolean {
  return judgeSnapshotVsCode(input) === 'stale'
}

/** 查看历史快照时那句话里，关于「新不新」的那一半 */
export function snapshotFreshnessText(verdict: SnapshotVsCode, input: SnapshotCodeInput): string {
  const head = text(input.headCommit)
  if (verdict === 'current') return `快照与代码当前提交（${head.slice(0, 8) || head}）一致。`
  if (verdict === 'stale') {
    if (text(input.snapshotCommit)) return '代码已经往前走了，这份快照比当前提交旧。'
    return '这份快照没有记录对应的提交，无法确认它是不是最新的。'
  }
  return ''
}
