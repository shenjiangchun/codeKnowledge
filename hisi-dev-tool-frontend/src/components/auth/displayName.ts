import { DISPLAY_NAME_MAX } from '@/api/user'

/**
 * 「修改我的姓名」输入框的校验：通过返回 true，不通过返回一句给使用者看的说明
 * （Element Plus 会把它显示在输入框下面）。两头的空格不算在长度里。
 */
export function validateDisplayNameInput(value: string): true | string {
  if (value.trim().length > DISPLAY_NAME_MAX) return `姓名最多 ${DISPLAY_NAME_MAX} 个字`
  return true
}

/** 改完姓名后的提示：填了就说改成了什么；清空了就说接下来显示的是用户名 */
export function renameDoneMessage(name: string, username: string | null): string {
  return name ? `姓名已改为「${name}」` : `已清空姓名，接下来显示用户名「${username ?? ''}」`
}
