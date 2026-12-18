import { describe, expect, it } from 'vitest'
import { renameDoneMessage, validateDisplayNameInput } from '../displayName'

describe('「修改我的姓名」输入框的校验', () => {
  it('32 个字以内通过；超过就给一句说明', () => {
    expect(validateDisplayNameInput('赵雷')).toBe(true)
    expect(validateDisplayNameInput('')).toBe(true)
    expect(validateDisplayNameInput('字'.repeat(32))).toBe(true)
    expect(validateDisplayNameInput('字'.repeat(33))).toBe('姓名最多 32 个字')
  })

  it('两头的空格不算在长度里', () => {
    expect(validateDisplayNameInput(`   ${'字'.repeat(32)}   `)).toBe(true)
    expect(validateDisplayNameInput(`  ${'字'.repeat(33)}  `)).toBe('姓名最多 32 个字')
  })
})

describe('改完姓名后的提示', () => {
  it('填了姓名：说改成了什么', () => {
    expect(renameDoneMessage('孙琦', 'sunqi')).toBe('姓名已改为「孙琦」')
  })

  it('清空了姓名：说接下来显示的是用户名', () => {
    expect(renameDoneMessage('', 'sunqi')).toBe('已清空姓名，接下来显示用户名「sunqi」')
  })
})
