/**
 * 成员机运行时注册指引里的纯函数（便于单测）。
 *
 * 启动器（hisi-runtime.cjs）会用 `--server` 直连后端 `/api/v1/runtime/**`，所以这里给成员复制的地址
 * 必须是**平台对外地址**（后端配置的 hisi-runtime.public-url，或按请求推断出的地址），
 * 不能是浏览器里前端开发服务器的 origin（例如 localhost:5173 在成员电脑上指向成员自己的电脑）。
 */

/** 注册指引里的启动命令（账号名/机器名由成员自己替换）。 */
export function guideCommand(server: string): string {
  return `node hisi-runtime.cjs --server ${server} --owner <你的账号名> --name <这台机器的名字>`
}

/** 判断一个地址是不是回环地址（localhost / 127.x / ::1 / 0.0.0.0）。 */
export function isLoopbackUrl(url: string): boolean {
  try {
    const host = new URL(url).hostname.toLowerCase().replace(/^\[|\]$/g, '')
    return host === 'localhost' || host === '::1' || host === '0.0.0.0'
      || host.startsWith('127.') || host.endsWith('.localhost')
  } catch {
    return false
  }
}
