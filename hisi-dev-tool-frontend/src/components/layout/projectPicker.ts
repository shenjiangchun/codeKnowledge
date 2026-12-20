/**
 * 「在看项目」抽屉里的找项目规则（最终轮 #20，2026-12-20）。
 *
 * 试用时候选有 52 行：没有搜索框，只能一行行翻；已经勾选的散在中间，看不出当前分析范围是哪几个。
 * 这里是两件纯计算：按关键字筛、已选的排前面。抽屉组件只负责把它们画出来。
 */
export interface PickableProject {
  name: string
  path: string
}

/** 关键字按空白拆成几个词，每个词都要在项目名或路径里出现（不分大小写）；没有关键字时全部命中 */
export function matchProjectQuery(project: PickableProject, query: string): boolean {
  const haystack = `${project.name}\n${project.path}`.toLowerCase()
  return query.toLowerCase().split(/\s+/).filter(Boolean).every(term => haystack.includes(term))
}

/** 已选的排前面，两组各自保持原来的顺序；不改传进来的数组 */
export function selectedFirst<T extends PickableProject>(
  list: T[], isSelected: (path: string) => boolean,
): T[] {
  return list
    .map((project, index) => ({ project, index }))
    .sort((a, b) => Number(isSelected(b.project.path)) - Number(isSelected(a.project.path)) || a.index - b.index)
    .map(entry => entry.project)
}

/** 按关键字筛 + 已选在前 */
export function pickableList<T extends PickableProject>(
  list: T[], query: string, isSelected: (path: string) => boolean,
): T[] {
  return selectedFirst(list.filter(p => matchProjectQuery(p, query)), isSelected)
}

/** 搜索落空时那句提示 */
export function noProjectMatchText(query: string): string {
  const trimmed = query.trim()
  return trimmed ? `没有匹配「${trimmed}」的项目：换个关键词，或点「重新扫描」看看新接入的仓库` : ''
}
