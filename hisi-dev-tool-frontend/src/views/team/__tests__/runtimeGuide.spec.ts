import { describe, expect, it } from 'vitest'
import { guideCommand, isLoopbackUrl } from '../runtimeGuide'

describe('runtimeGuide', () => {
  it('guideCommand 生成启动器注册命令（--server 用平台对外地址，不是前端开发服务器）', () => {
    expect(guideCommand('http://10.0.0.8:8080')).toBe(
      'node hisi-runtime.cjs --server http://10.0.0.8:8080 --owner <你的账号名> --name <这台机器的名字>'
    )
  })

  it('isLoopbackUrl 识别本机地址（成员电脑连不上）', () => {
    expect(isLoopbackUrl('http://localhost:5173')).toBe(true)
    expect(isLoopbackUrl('http://localhost:8080')).toBe(true)
    expect(isLoopbackUrl('http://127.0.0.1:8080')).toBe(true)
    expect(isLoopbackUrl('http://[::1]:8080')).toBe(true)
    expect(isLoopbackUrl('http://0.0.0.0:8080')).toBe(true)
    expect(isLoopbackUrl('http://10.0.0.8:8080')).toBe(false)
    expect(isLoopbackUrl('https://hisi.example.com')).toBe(false)
    expect(isLoopbackUrl('不是地址')).toBe(false)
  })
})
