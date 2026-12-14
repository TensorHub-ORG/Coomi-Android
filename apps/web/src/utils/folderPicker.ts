import { reactive } from 'vue'

/**
 * 应用内工作目录选择器（Promise 单例弹层）。
 * 参考 CoomiPlus 交互，复用官版 `/api/fs/list` + 手动输入与常用路径快捷跳转，
 * 避免 Android WebView 中 prompt 不可用或纯手打路径的繁琐体验。
 */
export interface FolderPickerState {
  open: boolean
  start: string
}

export const folderPicker = reactive<FolderPickerState>({ open: false, start: '' })

let resolver: ((path: string | null) => void) | null = null

/** 打开目录选择器；同一时间只允许一个请求，前一个未决请求按取消处理。 */
export function pickDirectory(start = ''): Promise<string | null> {
  resolver?.(null)
  folderPicker.start = start
  folderPicker.open = true
  return new Promise(resolve => {
    resolver = resolve
  })
}

/** 关闭选择器并交付选中的目录路径（null 表示取消）。 */
export function settleDirectory(path: string | null): void {
  const done = resolver
  resolver = null
  folderPicker.open = false
  folderPicker.start = ''
  done?.(path)
}

export function joinPath(base: string, name: string): string {
  if (!base) return name
  const separator = base.includes('\\') && !base.includes('/') ? '\\' : '/'
  return base.endsWith('/') || base.endsWith('\\') ? base + name : base + separator + name
}

/** 返回上一级目录；已在根（/ 或盘符根）时返回 null。 */
export function parentPath(path: string): string | null {
  if (!path) return null
  let value = path
  while (value.length > 1 && (value.endsWith('/') || value.endsWith('\\'))) {
    if (/^[A-Za-z]:[\\/]$/.test(value)) break
    value = value.slice(0, -1)
  }
  if (value === '/' || /^[A-Za-z]:[\\/]$/.test(value)) return null
  const index = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'))
  if (index < 0) return null
  let parent = value.slice(0, index)
  if (/^[A-Za-z]:$/.test(parent)) parent += '\\'
  return parent || (value.startsWith('/') ? '/' : null)
}

/**
 * 将工作目录路径格式化为紧凑易读的展示文案：
 * - 识别 Android 内部存储 `/storage/emulated/0/...` 与 `/sdcard/...`
 * - 保留末尾 1~2 段路径，超长时前置省略号，确保移动端输入框下方永不挤爆。
 */
export function formatCwdShort(raw: string, maxLen = 28): string {
  const trimmed = (raw || '').trim()
  if (!trimmed) return '选择工作目录'
  let normalized = trimmed.replace(/\\/g, '/')
  if (normalized.length > 1) normalized = normalized.replace(/\/+$/, '')
  if (normalized === '/storage/emulated/0' || normalized === '/sdcard') return '内部存储'
  if (normalized.startsWith('/storage/emulated/0/')) {
    normalized = '内部存储/' + normalized.slice('/storage/emulated/0/'.length)
  } else if (normalized.startsWith('/sdcard/')) {
    normalized = '内部存储/' + normalized.slice('/sdcard/'.length)
  }
  const parts = normalized.split('/').filter(Boolean)
  let display = normalized
  if (parts.length > 2) {
    display = '…/' + parts.slice(-2).join('/')
  }
  if (display.length > maxLen) {
    const tail = parts[parts.length - 1] || display
    display = tail.length > maxLen - 2 ? '…' + tail.slice(-(maxLen - 2)) : '…/' + tail
  }
  return display
}
