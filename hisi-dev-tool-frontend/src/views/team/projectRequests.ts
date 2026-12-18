/**
 * 建团队项目的申请（v7 试用 P15）在首页和「团队项目」页共用的文案。
 * 状态值以后端 ProjectRequestRepository 为准：PENDING / APPROVED / REJECTED。
 */
export type ProjectRequestStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | string

export function projectRequestStatusLabel(status: ProjectRequestStatus | null | undefined): string {
  switch (status) {
    case 'PENDING': return '待审批'
    case 'APPROVED': return '已通过'
    case 'REJECTED': return '未通过'
    default: return status || '未知'
  }
}

export function projectRequestTagType(status: ProjectRequestStatus | null | undefined): 'warning' | 'success' | 'info' {
  switch (status) {
    case 'PENDING': return 'warning'
    case 'APPROVED': return 'success'
    default: return 'info'
  }
}

/** 申请表单能不能提交：名称必填；驳回时理由必填（申请人要知道怎么改）。返回给用户看的原因，空串 = 可以提交。 */
export function projectRequestProblem(
  kind: 'create' | 'reject' | 'approve',
  form: { name: string; reason: string },
): string {
  if (kind === 'create') {
    if (!form.name.trim()) return '请输入项目名称'
    if (form.name.trim().length > 100) return '项目名称不能超过 100 个字'
    return ''
  }
  if (kind === 'reject' && !form.reason.trim()) return '驳回时请写一下原因，申请人好知道怎么改'
  return ''
}
