/**
 * 「分析项目」页：已在分析范围里的项目，分别落在哪个清单里（最终轮 #18）。
 *
 * 这一页有两个页签、两套候选：「本地项目」是按项目目录扫出来的 git 仓库，「远端项目」是登记 / 克隆的远端仓库。
 * 顶栏抽屉里选中的项目可能只出现在其中一个清单里——页头的「已选择 N 个」要能说清楚它在哪，
 * 表格的勾选和按钮上的计数也才会跟着对上。
 */

/** Windows 下反斜杠和正斜杠指的是同一个目录；大小写不敏感 */
export function samePath(a: string | null | undefined, b: string | null | undefined): boolean {
  const norm = (p: string | null | undefined) => String(p ?? '').replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase()
  const left = norm(a)
  return left !== '' && left === norm(b)
}

/** selected 里不在 known 清单中的那些（按原顺序） */
export function selectedOutsideList(selected: string[], known: Array<string | null | undefined>): string[] {
  return selected.filter(path => !known.some(k => samePath(path, k)))
}

/**
 * 页头提示：
 * - ''            已选项目都在本地仓库清单里，不用多说
 * - 'load-remote' 有已选项目不在本地清单里，远端清单还没读出来——调用方这时应该去把它读出来
 * - 'remote-tab'  不在本地清单里的已选项目在远端清单里（已克隆的远端项目），提示去「远端项目」页签
 * - 'not-in-list' 两个清单里都没有（项目目录配置变了、仓库被移走）：照旧按原路径分析，说清楚怎么换
 *
 * remotePaths 传 null 表示远端清单还没读出来。
 */
export type SelectionScopeHint = '' | 'load-remote' | 'remote-tab' | 'not-in-list'

export function selectionScopeHint(
  selected: string[],
  localPaths: Array<string | null | undefined>,
  remotePaths: Array<string | null | undefined> | null,
): SelectionScopeHint {
  const outside = selectedOutsideList(selected, localPaths)
  if (!outside.length) return ''
  if (remotePaths === null) return 'load-remote'
  const inRemote = outside.filter(path => remotePaths.some(remote => samePath(path, remote)))
  return inRemote.length ? 'remote-tab' : 'not-in-list'
}
