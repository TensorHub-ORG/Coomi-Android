<script setup lang="ts">
/**
 * 应用内工作目录选择器（底部抽屉）。
 * - 浏览官版后端 `/api/fs/list`，支持面包屑跳级、返回上级、常用目录快捷入口与手动输入路径；
 * - Android 原生支持时额外提供「授权外部目录」入口；
 * - 注册到 overlayStack，Android 物理返回键优先收起本弹层。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { apiGet } from '@/bridge/http'
import { isDemoMode } from '@/bridge/demoMode'
import { registerOverlay, unregisterOverlay } from '@/bridge/overlayStack'
import { folderPicker, joinPath, parentPath, settleDirectory } from '@/utils/folderPicker'
import CoomiIcon from './CoomiIcon.vue'

interface DirEntry { name: string; is_dir: boolean; path?: string }

const current = ref('')
const entries = ref<DirEntry[]>([])
const loading = ref(false)
const error = ref('')
const manualMode = ref(false)
const manualPath = ref('')
let loadToken = 0

const hasNativeAuthorize = computed(() => typeof window !== 'undefined' && typeof window.CoomiAndroid?.authorizeFolder === 'function')
const up = computed(() => parentPath(current.value))

const crumbs = computed(() => {
  const normalized = (current.value || '').replace(/\\/g, '/')
  if (!normalized || normalized === '/') return []
  const parts = normalized.split('/').filter(Boolean)
  const out: Array<{ label: string; path: string }> = []
  let acc = normalized.startsWith('/') ? '' : ''
  for (const part of parts) {
    acc = acc ? `${acc}/${part}` : (normalized.startsWith('/') ? `/${part}` : part)
    out.push({ label: part, path: acc })
  }
  return out.slice(-4)
})

const quickRoots = computed(() => {
  const list: Array<{ label: string; path: string }> = [
    { label: '工作区 /workspace', path: '/workspace' },
    { label: '根目录 /', path: '/' },
  ]
  if (folderPicker.start && !list.some(item => item.path === folderPicker.start)) {
    list.unshift({ label: '当前会话目录', path: folderPicker.start })
  }
  return list
})

const DEMO_TREE: Record<string, DirEntry[]> = {
  '/': [
    { name: 'workspace', is_dir: true, path: '/workspace' },
    { name: 'sdcard', is_dir: true, path: '/sdcard' },
  ],
  '/workspace': [
    { name: 'coomi-android', is_dir: true, path: '/workspace/coomi-android' },
    { name: 'notes', is_dir: true, path: '/workspace/notes' },
    { name: 'scripts', is_dir: true, path: '/workspace/scripts' },
  ],
  '/workspace/coomi-android': [
    { name: 'apps', is_dir: true, path: '/workspace/coomi-android/apps' },
    { name: 'docs', is_dir: true, path: '/workspace/coomi-android/docs' },
  ],
  '/sdcard': [
    { name: 'Download', is_dir: true, path: '/sdcard/Download' },
    { name: 'Documents', is_dir: true, path: '/sdcard/Documents' },
  ],
}

async function load(path: string): Promise<void> {
  const token = ++loadToken
  loading.value = true
  error.value = ''
  if (isDemoMode()) {
    const normalized = path || '/workspace'
    current.value = normalized
    manualPath.value = normalized
    entries.value = DEMO_TREE[normalized] ?? []
    loading.value = false
    return
  }
  try {
    const data = await apiGet<{ path?: string; entries?: DirEntry[] }>(`/api/fs/list?path=${encodeURIComponent(path || '')}`)
    if (token !== loadToken) return
    current.value = data.path ?? path
    manualPath.value = current.value
    entries.value = (data.entries ?? [])
      .filter(entry => entry.is_dir)
      .sort((a, b) => a.name.localeCompare(b.name))
  } catch (cause) {
    if (token !== loadToken) return
    entries.value = []
    current.value = path || current.value
    manualPath.value = current.value
    error.value = cause instanceof Error ? cause.message : '目录读取失败'
  } finally {
    if (token === loadToken) loading.value = false
  }
}

watch(() => [folderPicker.open, folderPicker.start] as const, ([open, start]) => {
  if (open) {
    manualMode.value = false
    manualPath.value = start || ''
    void load(start)
  }
})

function enter(entry: DirEntry): void {
  void load(entry.path || joinPath(current.value, entry.name))
}

function submitManual(): void {
  const target = manualPath.value.trim()
  if (!target) return
  settleDirectory(target)
}

function triggerAuthorizeFolder(): void {
  window.CoomiAndroid?.authorizeFolder?.()
  settleDirectory(null)
}

function onKey(event: KeyboardEvent): void {
  if (event.key === 'Escape' && folderPicker.open) settleDirectory(null)
}

window.addEventListener('keydown', onKey)
watch(() => folderPicker.open, open => {
  if (open) registerOverlay('folder-picker', () => settleDirectory(null))
  else unregisterOverlay('folder-picker')
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKey)
  unregisterOverlay('folder-picker')
})
</script>

<template>
  <Teleport to="body">
    <Transition name="fp-fade">
      <div v-if="folderPicker.open" class="scrim" @click.self="settleDirectory(null)">
        <div class="sheet" role="dialog" aria-modal="true" aria-label="选择工作目录">
          <div class="grip" />
          <header class="head">
            <button class="icon" type="button" aria-label="上一级" :disabled="!up" @click="up && load(up)">
              <CoomiIcon name="arrowLeft" :size="16" />
            </button>
            <div class="title-col">
              <strong>选择工作目录</strong>
              <span class="path" :title="current">{{ current || '加载目录…' }}</span>
            </div>
            <button
              class="icon"
              :class="{ active: manualMode }"
              type="button"
              aria-label="手动输入路径"
              title="手动输入路径"
              @click="manualMode = !manualMode"
            >
              <CoomiIcon name="pencil" :size="15" />
            </button>
            <button class="icon" type="button" aria-label="关闭" @click="settleDirectory(null)">
              <CoomiIcon name="close" :size="16" />
            </button>
          </header>

          <div v-if="manualMode" class="manual-row">
            <input
              v-model="manualPath"
              class="manual-input"
              placeholder="输入绝对路径，如 /workspace/project"
              spellcheck="false"
              @keyup.enter="submitManual"
            />
            <button class="manual-go" type="button" @click="load(manualPath.trim())">跳转</button>
          </div>

          <div class="quick-row">
            <button
              v-for="item in quickRoots"
              :key="item.path"
              class="quick-chip"
              :class="{ current: current === item.path }"
              type="button"
              @click="load(item.path)"
            >
              {{ item.label }}
            </button>
            <button v-if="hasNativeAuthorize" class="quick-chip accent" type="button" @click="triggerAuthorizeFolder">
              <CoomiIcon name="plus" :size="12" />
              <span>授权外部目录</span>
            </button>
          </div>

          <nav v-if="crumbs.length" class="crumbs" aria-label="路径层级">
            <button class="crumb root" type="button" @click="load('/')">/</button>
            <template v-for="(c, idx) in crumbs" :key="c.path">
              <span v-if="idx > 0" class="sep">/</span>
              <button class="crumb" :class="{ active: c.path === current }" type="button" @click="load(c.path)">
                {{ c.label }}
              </button>
            </template>
          </nav>

          <div class="list">
            <div v-if="loading" class="state">正在读取目录…</div>
            <div v-else-if="error" class="state err">
              <p>{{ error }}</p>
              <button class="retry-chip" type="button" @click="load(current || '/')">重试</button>
            </div>
            <div v-else-if="!entries.length" class="state">此目录下没有子目录，可直接点下方按钮选中当前目录</div>
            <template v-else>
              <button
                v-for="entry in entries"
                :key="entry.name"
                class="dir"
                type="button"
                @click="enter(entry)"
              >
                <span class="dir-ico"><CoomiIcon name="folder" :size="16" /></span>
                <span>{{ entry.name }}</span>
                <CoomiIcon name="chevronRight" :size="14" class="chev" />
              </button>
            </template>
          </div>

          <footer class="actions">
            <button class="nav ghost" type="button" @click="settleDirectory(null)">取消</button>
            <button
              class="nav primary"
              type="button"
              :disabled="!(manualMode ? manualPath.trim() : current)"
              @click="manualMode ? submitManual() : settleDirectory(current)"
            >
              选择此目录
            </button>
          </footer>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.scrim {
  position: fixed;
  inset: 0;
  z-index: 90;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  background: rgba(15, 21, 34, .42);
  -webkit-backdrop-filter: blur(4px);
  backdrop-filter: blur(4px);
}
.sheet {
  display: flex;
  flex-direction: column;
  width: 100%;
  max-width: 560px;
  max-height: 82vh;
  padding: 6px 14px calc(var(--safe-bottom) + 14px);
  border-radius: 20px 20px 0 0;
  border-top: 1px solid var(--border);
  background: var(--bg);
  box-shadow: var(--shadow-sheet);
}
.grip {
  width: 38px;
  height: 4px;
  margin: 4px auto 10px;
  border-radius: 999px;
  background: var(--border-strong);
}
.head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.icon {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  flex: none;
  border-radius: 11px;
  background: var(--fill);
  color: var(--text-2);
  transition: background .14s ease, color .14s ease;
}
.icon:active { background: var(--fill-press); }
.icon.active { background: var(--blue-soft); color: var(--blue); }
.icon:disabled { opacity: .35; }
.title-col {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.title-col strong {
  font-size: 14.5px;
  font-weight: 650;
  color: var(--text);
  line-height: 1.25;
}
.path {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-3);
}
.manual-row {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}
.manual-input {
  flex: 1;
  min-width: 0;
  height: 38px;
  padding: 0 11px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--bg-input);
  color: var(--text);
  font-family: var(--font-mono);
  font-size: 12.5px;
}
.manual-input:focus { border-color: var(--blue-border); }
.manual-go {
  flex: none;
  padding: 0 12px;
  border-radius: var(--r-sm);
  background: var(--blue-soft);
  color: var(--blue);
  font-size: 12.5px;
  font-weight: 600;
}
.quick-row {
  display: flex;
  flex-wrap: nowrap;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
  margin-top: 10px;
  padding-bottom: 2px;
}
.quick-row::-webkit-scrollbar { display: none; }
.quick-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex: none;
  height: 28px;
  padding: 0 10px;
  border: 1px solid var(--border);
  border-radius: var(--r-pill);
  background: var(--fill);
  color: var(--text-2);
  font-size: 11.5px;
  font-weight: 550;
  white-space: nowrap;
}
.quick-chip.current {
  border-color: var(--blue-border);
  background: var(--blue-soft);
  color: var(--blue);
}
.quick-chip.accent {
  border-color: var(--blue-border);
  color: var(--blue);
  background: color-mix(in srgb, var(--blue-soft) 55%, var(--bg));
}
.crumbs {
  display: flex;
  align-items: center;
  gap: 3px;
  overflow-x: auto;
  scrollbar-width: none;
  margin-top: 8px;
  padding: 4px 2px;
  font-family: var(--font-mono);
  font-size: 11.5px;
}
.crumbs::-webkit-scrollbar { display: none; }
.crumb {
  flex: none;
  padding: 2px 6px;
  border-radius: 6px;
  color: var(--text-3);
}
.crumb.active { color: var(--blue); background: var(--blue-soft); font-weight: 600; }
.sep { color: var(--text-3); opacity: .6; }
.list {
  flex: 1;
  min-height: 150px;
  max-height: 44vh;
  overflow-y: auto;
  margin-top: 8px;
  border: 1px solid var(--border);
  border-radius: var(--r-md);
  background: color-mix(in srgb, var(--fill) 45%, var(--bg));
  padding: 4px;
}
.list::-webkit-scrollbar-track { margin-block: 10px; }
.dir {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  min-height: 44px;
  padding: 6px 8px;
  border-radius: 10px;
  color: var(--text);
  font-size: 13.5px;
  text-align: left;
  transition: background .12s ease;
}
.dir:active { background: var(--fill-press); }
.dir-ico {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--blue-soft);
  color: var(--blue);
  flex: none;
}
.dir > span:nth-child(2) {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.chev { flex: none; color: var(--text-3); }
.state {
  padding: 32px 14px;
  text-align: center;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-3);
}
.state.err { color: var(--danger); }
.retry-chip {
  margin-top: 8px;
  padding: 5px 14px;
  border-radius: var(--r-pill);
  background: var(--fill-strong);
  color: var(--text);
  font-size: 12px;
}
.actions {
  display: grid;
  grid-template-columns: 1fr 1.4fr;
  gap: 8px;
  margin-top: 12px;
}
.nav {
  min-height: 44px;
  border-radius: var(--r-md);
  font-size: 14px;
  font-weight: 600;
}
.nav:disabled { opacity: .45; }
.nav.ghost { background: var(--fill-strong); color: var(--text-2); }
.nav.primary { background: var(--blue); color: #fff; }
.nav.primary:active { background: var(--blue-press); }

.fp-fade-enter-active, .fp-fade-leave-active { transition: opacity .2s ease; }
.fp-fade-enter-active .sheet, .fp-fade-leave-active .sheet { transition: transform .24s cubic-bezier(.22, 1, .36, 1); }
.fp-fade-enter-from, .fp-fade-leave-to { opacity: 0; }
.fp-fade-enter-from .sheet, .fp-fade-leave-to .sheet { transform: translateY(28px); }
@media (prefers-reduced-motion: reduce) {
  .fp-fade-enter-active, .fp-fade-leave-active,
  .fp-fade-enter-active .sheet, .fp-fade-leave-active .sheet { transition: none; }
}
</style>
