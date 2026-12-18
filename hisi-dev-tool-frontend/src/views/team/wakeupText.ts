/** 唤醒规则的类型说明：issue 抽屉和「定时自动化」页共用同一份叫法 */
export interface WakeupKindInfo {
  value: string
  label: string
  hint: string
}

export const WAKEUP_KINDS: WakeupKindInfo[] = [
  { value: 'comment', label: '有人评论时', hint: '评论里 @到这个智能体才会唤醒（「确认/驳回/追问」这类门禁回复除外）；普通讨论不会触发' },
  { value: 'time_once', label: '到某个时间点', hint: '' },
  { value: 'time_periodic', label: '按周期反复', hint: '' },
  { value: 'field_change', label: '状态变为…时', hint: '' },
  { value: 'run_done', label: '上一次运行结束时', hint: '这个 issue 上的智能体运行一结束就唤醒' },
  { value: 'subtasks_done', label: '子任务全部完成时', hint: '所有子任务都已完成时唤醒' },
  { value: 'mr_ci', label: '关联 MR 被合并时', hint: 'CodeHub Webhook 送来关联合并请求的合并事件时唤醒' },
  { value: 'other_issue_status', label: '另一个 issue 变状态时', hint: '' },
  { value: 'raw_event', label: '收到原始事件时', hint: '按事件模式匹配（高级用法，暂只支持规则 {}）' },
]

export function wakeupKindLabel(kind: string): string {
  return WAKEUP_KINDS.find(k => k.value === kind)?.label ?? kind
}
