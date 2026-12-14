/**
 * 报错显式询问桥接：仅在真实出现异常时通知原生弹出询问窗口，
 * 由用户主动确认是否上报本次错误；无静默上报或后台队列。
 */
export function reportErrorToNative(type: string, title: string, detail?: string): void {
  try {
    window.CoomiAndroid?.reportError?.(type, title, detail ?? '')
  } catch {
    /* 桥不可用时静默 */
  }
}
