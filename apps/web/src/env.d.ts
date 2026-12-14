/// <reference types="vite/client" />

interface Window {
  __coomiHandleSystemBack?: () => boolean
  __coomiApplyAppearance?: (config: AppearanceConfig) => void
  CoomiAndroid?: {
    openDashboard(): void
    setControlSession?(sessionId: string, providerId: string, model: string): void
    importFiles?(): void
    importFilesForRequest?(requestId: string): void
    authorizeFolder?(): void
    exportFile?(path: string, suggestedName: string): void
    exportFileForRequest?(requestId: string, path: string, suggestedName: string): void
    openFile?(path: string): void
    /** 保存图片（data URL）到相册或下载目录。 */
    saveImageData?(dataUrl: string, fileName: string): void
    /** 通知原生层任务运行状态（更新通知栏：执行中 / 已完成）。 */
    updateTaskStatus?(status: string): void
    /** 真实运行时异常发生时触发原生询问弹窗（仅用户确认后才单次上报）。 */
    reportError?(type: string, title: string, detail?: string): void
    getThemeMode?(): string
    setThemeMode?(mode: string): void
    getDigitalLifeEnabled?(): boolean
    setDigitalLifeEnabled?(enabled: boolean): void
    getAppearanceConfig?(): string
    setMottoFont?(font: 'default' | 'guofeng'): void
    /** 当前安装的 versionCode（检查更新页对比用）。 */
    getAppVersionCode?(): number
    /** 下载并安装更新 APK（url 为 APK 直链，version 用于文件名/提示）。 */
    installApk?(url: string, version: string): void
    /** 双通道更新：读取本地版本名（展示用，原生缺失时降级为 build 码）。 */
    getAppVersionName?(): string
    /** 小窗聊天：把当前聊天移入原生悬浮窗（本线原生提供）。 */
    openFloatingWindow?(): void
    /** 测试通道红点开关读取/写入（仅 Coomi 本线原生提供）。 */
    getUpdateRemindersEnabled?(): boolean
    setUpdateRemindersEnabled?(enabled: boolean): void
    getTestUpdateDotEnabled?(): boolean
    closeHostActivity?(): void
    updateTaskStatusDetails?(status: string, sessionId: string, background: boolean): void
    setDisplayScale?(scale: number): void
    getQuickCommands?(): string
    setQuickCommands?(json: string): boolean
    getTaskNotifyEnabled?(): boolean
    setTaskNotifyEnabled?(enabled: boolean): void
    speak?(text: string): void
    ttsStop?(): void
    setTtsRate?(rate: number): void
    setTestUpdateDotEnabled?(enabled: boolean): void
    /** 无控制台架构统一设置页桥接能力。 */
    isDemoMode?(): boolean
    getEnginePort?(): number
    getEngineLogTail?(lines: number): string
    copyText?(text: string): boolean
    openTerminal?(): void
    openTui?(): void
    openBackup?(): void
    openPermissions?(): void
    openStorageSettings?(): void
    openAppearanceSettings?(): void
    openAppInfo?(): void
    openWebUiExternal?(): void
    restartEngine?(): void
    stopEngine?(): void
    /** 控制模式（无障碍 / 悬浮层）。 */
    isAccessibilityEnabled?(): boolean
    requestAccessibilityPermission?(): void
    isOverlayGranted?(): boolean
    requestOverlayPermission?(): void
    openQQGroup?(): void
  }
}

interface AppearanceConfig {
  mottoFont?: 'default' | 'guofeng'
  customEnabled?: boolean
  colors?: Record<string, string>
  chatBackground?: boolean
  chatMask?: number
  revision?: number
}

declare module '*.vue' {
  import type { DefineComponent } from 'vue'
  const component: DefineComponent<{}, {}, any>
  export default component
}

declare module 'vue-virtual-scroller' {
  import type { DefineComponent } from 'vue'

  export const DynamicScroller: DefineComponent
  export const DynamicScrollerItem: DefineComponent
}
