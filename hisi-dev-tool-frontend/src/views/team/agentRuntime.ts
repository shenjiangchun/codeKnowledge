import type { PlatformCapabilities } from '@/api/team-ops'

/**
 * 智能体「执行位置」的说明文字（v7 试用 P10 / F17）。
 * 执行位置留空 = 平台内置运行时。界面上要写清楚它能做什么：改不了代码的执行器不能显示成「可以交付代码」；
 * 需要项目代码目录而项目没登记时，提示去登记。纯函数，AgentsView 只负责展示。
 */
export interface RuntimeCapabilityCopy {
  /** 一句话：这个执行位置能不能交付代码 */
  deliverText: string
  /** 后端给的能力说明原文（没有就空串） */
  capability: string
  /** 需要用户去处理的事（登记代码目录）；没有就空串 */
  warning: string
  /** 标签颜色 */
  tag: 'success' | 'warning' | 'danger' | 'info'
}

export function platformCapabilityCopy(
  cap: PlatformCapabilities | null | undefined,
  opts: { projectHasCodeDir: boolean; projectName?: string } = { projectHasCodeDir: true },
): RuntimeCapabilityCopy {
  if (!cap) {
    return { deliverText: '平台内置运行时（正在读取它的能力说明…）', capability: '', warning: '', tag: 'info' }
  }
  let deliverText = '能力说明还没拿到：以任务实际执行结果为准'
  let tag: RuntimeCapabilityCopy['tag'] = 'info'
  if (cap.canDeliverCode === false) {
    deliverText = '不能交付代码：只能做分析、出方案和回答，改不了项目里的代码'
    tag = 'danger'
  } else if (cap.canDeliverCode === true) {
    if (cap.simulated) {
      deliverText = '目前是模拟执行：能走完交付流程，但不会真的改代码'
      tag = 'warning'
    } else {
      deliverText = '可以交付代码：能在项目的代码目录里改代码、跑测试'
      tag = 'success'
    }
  }
  let warning = ''
  if (cap.needsProjectCodeDir && !opts.projectHasCodeDir) {
    // 2026-12-16 角色复测：以前写「任务会一直排队」，实测不登记任务也照跑——只是读不了代码、交不了代码改动
    warning = opts.projectName
      ? `团队项目「${opts.projectName}」还没有登记代码目录：到「团队项目」编辑项目，填上服务器上的代码目录（git 仓库）。不登记任务也能跑，但智能体读不了代码、交付不了代码改动。`
      : '这个执行位置需要项目登记代码目录：到「团队项目」编辑项目，填上服务器上的代码目录（git 仓库）。不登记任务也能跑，但智能体读不了代码、交付不了代码改动。'
  }
  return { deliverText, capability: (cap.capability ?? '').trim(), warning, tag }
}

/** 列表里「执行位置」一列：留空的智能体显示成「平台内置」，并带上能不能交付代码 */
export function runtimeCell(
  runtimeId: string | number | null | undefined,
  runtimeName: string | null | undefined,
  cap: PlatformCapabilities | null | undefined,
): { text: string; note: string; tag: 'success' | 'warning' | 'danger' | 'info'; title: string } {
  const builtin = runtimeId == null || runtimeId === '' || runtimeName === null
  if (!builtin) return { text: runtimeName ?? '', note: '', tag: 'info', title: '成员电脑上接入的运行时' }
  const copy = platformCapabilityCopy(cap)
  const note = cap?.canDeliverCode === false
    ? '不能交付代码'
    : cap?.canDeliverCode === true ? (cap.simulated ? '模拟执行' : '可交付代码') : ''
  return { text: '平台内置', note, tag: copy.tag, title: [copy.deliverText, copy.capability].filter(Boolean).join('；') }
}

/**
 * 删除智能体之后的提示（2026-12-21）：它名下排队中的任务由后端一并取消——没有人会来认领它们了。
 * 以前只删智能体，任务一直挂着等人来点「取消」（研究环境里 3 条排了 4 天）。取消了几条要在这里说一声。
 */
export function agentRemovedCopy(cancelledTasks: number | null | undefined): string {
  if (!cancelledTasks || cancelledTasks <= 0) return '已删除'
  return `已删除，并取消了它名下 ${cancelledTasks} 个排队中的任务`
}
