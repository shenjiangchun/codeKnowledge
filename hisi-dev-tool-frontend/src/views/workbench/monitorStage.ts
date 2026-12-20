/**
 * 运行监视器一打开选中哪个阶段（工作台走查 2026-12-20）。
 *
 * 跑完的运行，后端的 stageIndex 停在「最后一个阶段再往后一位」（等于阶段数）。以前直接拿它当下标，
 * 标题栏是空的、面板写着「该阶段还没有产物」，要手动点一下最后一个阶段才看得到提交信息。
 * 这里夹到最后一个阶段。
 */

/** 运行推进到 stageIndex 时监视器该选中的阶段下标：夹在 [0, stageCount - 1]；一个阶段都没有时为 0。 */
export function followingStageIndex(stageIndex: number | null | undefined, stageCount: number): number {
  const count = Math.max(0, Math.floor(stageCount) || 0)
  if (count === 0) return 0
  const index = Math.max(0, Math.floor(Number(stageIndex ?? 0)) || 0)
  return Math.min(index, count - 1)
}
