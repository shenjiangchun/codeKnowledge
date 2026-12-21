/**
 * 分析类页面「谁能新建」和「空状态文案」的统一口径。
 *
 * v7 拍板①（2026-12-17）：发起分析（RAM 需求分析/项目现状/合入分析）= 管理员、负责人、成员均可；
 * 后端 AdminOnlyInterceptor 已放行 POST /api/ram/** 与 POST /api/merge-analysis/sessions，
 * 前端三个新建路由也不再挂 requiresAdmin。空状态文案据此统一，不再区分身份。
 */
export type AnalysisKind = 'ram-demand' | 'ram-status' | 'merge' | 'log'

export function canCreateAnalysis(_isAdmin: boolean): boolean {
  // 拍板①：登录即可发起分析；保留参数签名以兼容既有调用与测试
  return true
}

export function analysisEmptyText(kind: AnalysisKind, _isAdmin: boolean): string {
  switch (kind) {
    case 'ram-demand': return '还没有分析会话——点右上角「创建新分析」开始'
    case 'ram-status': return '还没有分析会话——点「创建新分析」开始一次项目现状分析'
    case 'merge': return '还没有分析会话——点「新建分析」开始'
    case 'log': return '还没有分析报告——在「日志查询」页签粘贴异常堆栈，点「开始分析」'
  }
}
