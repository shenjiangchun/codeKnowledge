import request from '@/utils/request'
import type { GitRepositoryInfo } from '@/types/callchain'

export const projectApi = {
  // 获取项目列表
  getProjects() {
    return request.get('/projects/list')
  },

  // 克隆项目
  clone(data: { url: string; branch?: string; directory?: string }) {
    return request.post('/projects/clone', data)
  },

  // 扫描项目目录中的 Git 仓库
  scanGitRepos() {
    return request.get<GitRepositoryInfo[]>('/projects/scan-git-repos')
  }
}

/**
 * 代码仓库候选为空时的引导（v7 试用 P39）。
 *
 * 各分析页的项目选择器候选 = 服务器扫描到的本地仓库 + 已克隆的远端项目。
 * 全新部署里项目目录还没配、也没克隆过项目时两个接口都返回空，下拉里只有一行「No Data」，
 * 普通成员既不知道为什么是空的、也不知道该找谁——而配置项目目录只有管理员能做。
 */
export function emptyProjectCandidatesHint(opts: { canManualPath?: boolean } = {}): string {
  const base = '没有可选的代码仓库。代码仓库登记在服务器上：请管理员在「系统设置」里配置项目目录，或在「分析项目」里克隆项目，配好后点「刷新」。'
  return opts.canManualPath ? `${base}知道服务器上的项目路径的话，也可以直接在下方按路径添加。` : base
}
