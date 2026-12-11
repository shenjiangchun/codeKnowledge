import type { SelectInstance } from 'element-plus'

/**
 * 收起 el-select 的下拉层，焦点留在输入框（继续输入会重新展开）。
 *
 * 用在多选上，每选一项收一次：Element Plus 默认保留关键字且不收起，候选一多，
 * 下拉层就盖住对话框底部的「添加」「创建」，点按钮会误选到压在下面的那一项。
 */
export function collapseSelect(select: SelectInstance | null | undefined): void {
  // Element Plus 没给 states.expanded 写类型声明（运行时一直在）；万一将来没有，退回 blur（同样会收起）
  const states = select?.states as { expanded?: boolean } | undefined
  if (states && 'expanded' in states) states.expanded = false
  else select?.blur?.()
}
