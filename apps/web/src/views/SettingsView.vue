<script setup lang="ts">
/**
 * 统一设置中心（实底固定顶栏 + 4 分类顶部导航标签 + 跨标签实时搜索）。
 * 完整承接原控制台与对话/能力/运行/应用全部设置项；
 * 顶部采用不透明实底 PageHead 与导航栏，彻底杜绝滚动内容与标题重叠。
 */
import { computed, ref, onMounted, onBeforeUnmount, nextTick, watch } from 'vue'
import { useRouter } from 'vue-router'
import { goBack } from '@/bridge/navigation'
import {
  useConfigStore,
  DEFAULT_CONNECTION_SETTINGS,
  PERMISSION_MODES,
  REASONING_EFFORTS,
  type ConnectionSettings,
} from '@/stores/config'
import { useSessionStore } from '@/stores/session'
import { useSessionsStore } from '@/stores/sessions'
import { useConnectionStore } from '@/stores/connection'
import { authedFetch } from '@/bridge/http'
import { hasNativeTts } from '@/bridge/tts'
import { settingsTab, settingsScroll, type SettingsTabId } from '@/stores/viewState'
import type { PermissionMode } from '@/protocol/commands'
import AutoCompactionSettings from '@/components/AutoCompactionSettings.vue'
import ReasoningEffortSlider from '@/components/ReasoningEffortSlider.vue'
import PageHead from '@/components/PageHead.vue'
import CoomiIcon from '@/components/CoomiIcon.vue'

const router = useRouter()
const config = useConfigStore()
const session = useSessionStore()
const sessions = useSessionsStore()
const connection = useConnectionStore()

const TABS: ReadonlyArray<{ id: SettingsTabId; label: string }> = [
  { id: 'chat', label: '对话' },
  { id: 'capabilities', label: '能力' },
  { id: 'runtime', label: '运行' },
  { id: 'app', label: '应用' },
]

const activeTab = settingsTab
const activeTabIndex = computed(() => Math.max(0, TABS.findIndex(t => t.id === activeTab.value)))
const body = ref<HTMLElement | null>(null)
const searchInput = ref<HTMLInputElement | null>(null)
const searchOpen = ref(false)
const query = ref('')

// ── 可展开的内联高级配置面板（保持主列表清爽，点开即改）──
const openPanels = ref<Record<string, boolean>>({
  aiControls: false,
  modelQuick: false,
  overload: false,
  connection: false,
})
function togglePanel(key: string) {
  openPanels.value[key] = !openPanels.value[key]
}

async function toggleSearch() {
  if (searchOpen.value) {
    query.value = ''
    searchOpen.value = false
    return
  }
  searchOpen.value = true
  await nextTick()
  searchInput.value?.focus()
}

// 切换标签时按分类独立保存与恢复滚动位置
watch(activeTab, async (nextTab, prevTab) => {
  if (body.value && prevTab) settingsScroll.set(prevTab, body.value.scrollTop)
  await nextTick()
  if (body.value) body.value.scrollTop = settingsScroll.get(nextTab) ?? 0
})

// ── 引擎日志浮层 ──
const logModalOpen = ref(false)
const engineLogText = ref('')
const copyNotice = ref('')
let copyNoticeTimer: ReturnType<typeof setTimeout> | null = null

function flashNotice(text: string) {
  copyNotice.value = text
  if (copyNoticeTimer) clearTimeout(copyNoticeTimer)
  copyNoticeTimer = setTimeout(() => { copyNotice.value = '' }, 2400)
}

function openEngineLogs() {
  try {
    engineLogText.value = window.CoomiAndroid?.getEngineLogTail?.(160) || '暂无引擎日志记录。'
  } catch {
    engineLogText.value = '无法读取引擎日志。'
  }
  logModalOpen.value = true
}

function copyTextSafe(text: string, label: string) {
  let ok = false
  try {
    if (window.CoomiAndroid?.copyText) ok = window.CoomiAndroid.copyText(text)
  } catch { /* fallback */ }
  if (!ok && navigator.clipboard?.writeText) {
    void navigator.clipboard.writeText(text).then(() => flashNotice(`${label}已复制`))
    return
  }
  flashNotice(ok ? `${label}已复制` : '复制失败')
}

// ── 原生桥接能力探测 ──
const hasAndroidBridge = computed(() => typeof window !== 'undefined' && !!window.CoomiAndroid)
const isDemo = computed(() => {
  try { return !!window.CoomiAndroid?.isDemoMode?.() } catch { return false }
})
const appVersionName = computed(() => {
  try { return window.CoomiAndroid?.getAppVersionName?.() || '1.5.0' } catch { return '1.5.0' }
})

// ── 连接与重试表单 ──
const connectionDraft = ref<ConnectionSettings>({ ...config.connectionSettings })
const reconnectInitialSeconds = ref(config.connectionSettings.reconnectInitialDelayMs / 1000)
const reconnectMaxSeconds = ref(config.connectionSettings.reconnectMaxDelayMs / 1000)
const connectionError = ref('')
const connectionSaved = ref(false)

/** 当前模型实际支持的推理档位；null 表示未知（保持全部可选项）。 */
const supportedReasoningEfforts = ref<string[] | null>(null)
const canDisableReasoning = ref(true)
const reasoningOptions = computed(() => REASONING_EFFORTS.filter(item => {
  if (item.value === 'auto') return true
  if (item.value === 'off') return canDisableReasoning.value
  return supportedReasoningEfforts.value === null || supportedReasoningEfforts.value.includes(item.value)
}))

watch([() => config.currentProviderId, () => config.currentModel], async ([providerId, model]) => {
  if (!providerId || !model) { supportedReasoningEfforts.value = null; canDisableReasoning.value = true; return }
  try {
    const res = await authedFetch(`/api/model-capabilities?provider_id=${encodeURIComponent(providerId)}&model=${encodeURIComponent(model)}`)
    if (!res.ok) throw new Error(String(res.status))
    const data = await res.json()
    const reasoning = data?.reasoning
    if (reasoning?.supported) {
      supportedReasoningEfforts.value = Array.isArray(reasoning.efforts) && reasoning.efforts.length ? reasoning.efforts : null
      canDisableReasoning.value = reasoning.can_disable !== false
    } else {
      supportedReasoningEfforts.value = []
      canDisableReasoning.value = false
    }
  } catch {
    supportedReasoningEfforts.value = null
    canDisableReasoning.value = true
  }
}, { immediate: true })

watch(reasoningOptions, options => {
  if (!options.some(item => item.value === config.reasoningEffort)) session.setReasoningEffort('auto')
})

function resetConnectionSettings() {
  connectionDraft.value = { ...DEFAULT_CONNECTION_SETTINGS }
  reconnectInitialSeconds.value = DEFAULT_CONNECTION_SETTINGS.reconnectInitialDelayMs / 1000
  reconnectMaxSeconds.value = DEFAULT_CONNECTION_SETTINGS.reconnectMaxDelayMs / 1000
  void saveConnectionSettings()
}

async function saveConnectionSettings() {
  connectionError.value = ''
  connectionSaved.value = false
  if (!Number.isInteger(connectionDraft.value.providerRetryCount)
    || connectionDraft.value.providerRetryCount < 0 || connectionDraft.value.providerRetryCount > 10) {
    connectionError.value = '模型重试次数需为 0 - 10 的整数'
    return
  }
  if (!Number.isInteger(connectionDraft.value.maxConcurrentTasks)
    || connectionDraft.value.maxConcurrentTasks < 1 || connectionDraft.value.maxConcurrentTasks > 20) {
    connectionError.value = '会话并发数需为 1 - 20 的整数'
    return
  }
  if (!Number.isInteger(connectionDraft.value.wsRetryCount)
    || connectionDraft.value.wsRetryCount < 0 || connectionDraft.value.wsRetryCount > 100) {
    connectionError.value = 'WebSocket 重连次数需为 0 - 100 的整数'
    return
  }
  if (!Number.isFinite(reconnectInitialSeconds.value)
    || reconnectInitialSeconds.value < 0.5 || reconnectInitialSeconds.value > 60) {
    connectionError.value = '首次重连间隔需在 0.5 - 60 秒之间'
    return
  }
  if (!Number.isFinite(reconnectMaxSeconds.value)
    || reconnectMaxSeconds.value < 1 || reconnectMaxSeconds.value > 120) {
    connectionError.value = '最大重连间隔需在 1 - 120 秒之间'
    return
  }
  if (reconnectMaxSeconds.value < reconnectInitialSeconds.value) {
    connectionError.value = '最大重连间隔不能小于首次重连间隔'
    return
  }
  const value: ConnectionSettings = {
    ...connectionDraft.value,
    reconnectInitialDelayMs: Math.round(reconnectInitialSeconds.value * 1000),
    reconnectMaxDelayMs: Math.round(reconnectMaxSeconds.value * 1000),
  }
  if (await config.saveConnectionSettings(value)) {
    connectionDraft.value = { ...config.connectionSettings }
    connectionSaved.value = true
    session.reconnect()
  } else connectionError.value = '保存失败，请确认引擎已连接'
}

const gmError = ref('')
async function toggleGlobalMemory() {
  gmError.value = ''
  try {
    await config.toggleGlobalMemory()
  } catch (e) {
    gmError.value = e instanceof Error ? e.message : String(e)
  }
}

const taskNotifySupported = ref(false)
const taskNotifyEnabled = ref(true)
function toggleTaskNotify() {
  const next = !taskNotifyEnabled.value
  taskNotifyEnabled.value = next
  try { window.CoomiAndroid?.setTaskNotifyEnabled?.(next) } catch { /* ignore */ }
}

const nativeTts = ref(hasNativeTts())
const MODE_ICON: Record<PermissionMode, string> = { ask: 'shield', auto: 'bolt', full: 'plusCircle', minimal: 'terminal' }

const modelRows = computed(() =>
  config.providers.flatMap(p =>
    p.models.map(m => ({ key: p.id + '::' + m, providerId: p.id, provider: p.name, model: m })),
  ),
)

function isCurrent(providerId: string, model: string): boolean {
  return config.currentProviderId === providerId && config.currentModel === model
}

// ── 实时搜索（输入关键词时自动跨全部 4 个分类匹配）──
const normQuery = computed(() => query.value.trim().toLowerCase())
const isSearching = computed(() => normQuery.value.length > 0)

function matches(...terms: string[]): boolean {
  if (!normQuery.value) return true
  return terms.some(t => t.toLowerCase().includes(normQuery.value))
}

function inTab(tab: SettingsTabId): boolean {
  return isSearching.value || activeTab.value === tab
}

const showChatModel = computed(() =>
  inTab('chat') && matches('模型', '提供商', 'provider', 'api', 'key', '快速切换', '超载', 'overload'),
)
const showChatPolicy = computed(() =>
  inTab('chat') && matches('权限', '计划模式', '全局记忆', '推理', '思考', '工具上限', '压缩', '上下文', '策略'),
)
const showChatPersona = computed(() =>
  inTab('chat') && matches('身份', '定位', 'persona', '快捷指令', 'quick', '提示词'),
)

const showCapExt = computed(() =>
  inTab('capabilities') && matches('拓展', '能力', 'mcp', 'skill', '联网', '广场', '工作流', 'workflow', '钩子', 'hook'),
)
const showCapStudio = computed(() =>
  inTab('capabilities') && matches('工作室', 'studio', '协同', 'collab', '工作台', '群聊', 'im', '浏览器', 'browser', '提示词', 'prompt', '笔记', 'note'),
)
const showCapLife = computed(() =>
  inTab('capabilities') && matches('生命体', '数字生命体', 'life', '记忆库', '心情', '日记', 'journal'),
)

const showRunEngine = computed(() =>
  inTab('runtime') && matches('引擎', 'proot', 'linux', 'runtime', '主机', '重启', '停止', '日志'),
)
const showRunDev = computed(() =>
  inTab('runtime') && matches('终端', 'termux', 'shell', 'tui', 'webui', '连接', '重试', '并发', 'websocket', '迭代', '自定义迭代'),
)
const showRunData = computed(() =>
  inTab('runtime') && matches('备份', '导入', '会话', '历史', 'sessions', '记忆', 'memory'),
)
const showRunOps = computed(() =>
  inTab('runtime') && matches('git', '分支', '版本', '还原', '快照', 'restore', '运维', '诊断', 'ops', '数据工具', 'data'),
)

const showAppUi = computed(() =>
  inTab('app') && matches('外观', '主题', '颜色', '背景', '动画', '极简', '瀑布流', '卡片', '底框', '边框', '语音', '朗读', 'tts', '语速'),
)
const showAppPerms = computed(() =>
  inTab('app') && (hasAndroidBridge.value || taskNotifySupported.value) && matches('权限', '通知', '电池', '自启动', '悬浮窗', '存储', '任务'),
)
const showAppPrivacy = computed(() =>
  inTab('app') && matches('用量', 'token', '清理', '维护', '缓存', '统计'),
)
const showAppAbout = computed(() =>
  inTab('app') && matches('更新', '版本', 'update', '应用信息', '关于', '系统设置'),
)

const anyGroupHit = computed(() =>
  showChatModel.value || showChatPolicy.value || showChatPersona.value
  || showCapExt.value || showCapStudio.value || showCapLife.value
  || showRunEngine.value || showRunDev.value || showRunData.value || showRunOps.value
  || showAppUi.value || showAppPerms.value || showAppPrivacy.value || showAppAbout.value,
)

const opsShortcuts = [
  { path: '/git', icon: 'git', label: 'Git 面板', desc: '分支与同步', terms: ['git', '分支', '版本'] },
  { path: '/restore', icon: 'clock', label: '一键还原', desc: '快照与回退', terms: ['还原', '快照', 'restore'] },
  { path: '/ops', icon: 'wrench', label: '运维诊断', desc: '网络与凭据', terms: ['运维', '诊断', 'ops'] },
  { path: '/data', icon: 'grep', label: '数据工具', desc: '统计与导出', terms: ['数据工具', '导出', 'data'] },
] as const

onMounted(async () => {
  if (router.currentRoute.value.hash === '#overload-model') {
    activeTab.value = 'chat'
    openPanels.value.overload = true
  }
  await nextTick()
  if (router.currentRoute.value.hash === '#overload-model') {
    document.getElementById('overload-model')?.scrollIntoView({ block: 'start' })
  } else if (body.value) {
    body.value.scrollTop = settingsScroll.get(activeTab.value) ?? 0
  }

  void config.fetchCustomPrompt()
  if (config.providers.length === 0) void config.fetchProviders()
  if (await config.fetchConnectionSettings()) {
    connectionDraft.value = { ...config.connectionSettings }
    reconnectInitialSeconds.value = config.connectionSettings.reconnectInitialDelayMs / 1000
    reconnectMaxSeconds.value = config.connectionSettings.reconnectMaxDelayMs / 1000
  }
  taskNotifySupported.value = typeof window.CoomiAndroid?.getTaskNotifyEnabled === 'function'
  if (taskNotifySupported.value) {
    try { taskNotifyEnabled.value = window.CoomiAndroid?.getTaskNotifyEnabled?.() ?? true } catch { /* ignore */ }
  }
})

onBeforeUnmount(() => {
  if (body.value) settingsScroll.set(activeTab.value, body.value.scrollTop)
  if (copyNoticeTimer) clearTimeout(copyNoticeTimer)
})

function callNative(
  action:
    | 'openAppearanceSettings'
    | 'restartEngine'
    | 'stopEngine'
    | 'openTerminal'
    | 'openTui'
    | 'openWebUiExternal'
    | 'openBackup'
    | 'openPermissions'
    | 'openStorageSettings'
    | 'openAppInfo',
  fallbackMsg = '仅在 Android 客户端可用',
) {
  const fn = typeof window !== 'undefined' ? window.CoomiAndroid?.[action] : undefined
  if (typeof fn === 'function') fn.call(window.CoomiAndroid)
  else flashNotice(fallbackMsg)
}
</script>

<template>
  <div class="page">
    <!-- 完全不透明的实底固定头部：标准 PageHead + 可展开搜索 + 顶部 4 分类导航标签 -->
    <div class="settings-head">
      <PageHead title="设置" @back="goBack(router, '/')">
        <template #right>
          <span class="head-status" :class="{ on: connection.isOpen }" :title="connection.label">
            <i />
            <span>{{ isDemo ? '演示' : `v${appVersionName}` }}</span>
          </span>
          <button
            class="icon-btn"
            :class="{ active: searchOpen }"
            type="button"
            :aria-label="searchOpen ? '收起搜索' : '搜索设置'"
            @click="toggleSearch"
          >
            <CoomiIcon :name="searchOpen ? 'close' : 'search'" :size="18" />
          </button>
        </template>
      </PageHead>

      <div v-if="searchOpen" class="search-wrap">
        <div class="search">
          <CoomiIcon name="search" :size="16" />
          <input
            ref="searchInput"
            v-model="query"
            type="search"
            placeholder="跨全部分类搜索设置项、能力、引擎或权限…"
            enterkeyhint="search"
          />
          <button v-if="query" class="clear" type="button" aria-label="清空" @click="query = ''">
            <CoomiIcon name="close" :size="11" />
          </button>
        </div>
      </div>

      <nav v-if="!isSearching" class="nav-tabs" role="tablist" aria-label="设置分类">
        <button
          v-for="tab in TABS"
          :key="tab.id"
          role="tab"
          type="button"
          class="nav-tab"
          :class="{ on: activeTab === tab.id }"
          :aria-selected="activeTab === tab.id"
          @click="activeTab = tab.id"
        >
          {{ tab.label }}
        </button>
        <span
          class="nav-indicator"
          aria-hidden="true"
          :style="{ transform: `translateX(${activeTabIndex * 100}%)` }"
        />
      </nav>
      <div v-else class="search-scope">正在跨全部分类检索 “{{ query.trim() }}”</div>
    </div>

    <main ref="body" class="body">
      <p v-if="copyNotice" class="toast-inline">{{ copyNotice }}</p>
      <p v-if="!anyGroupHit" class="no-hit">未找到包含“{{ query }}”的设置项</p>

      <!-- ════════════════════ Tab 1：对话 ════════════════════ -->
      <template v-if="showChatModel">
        <p class="sec-label">模型配置</p>
        <div class="group">
          <button v-if="matches('模型', '提供商', 'provider', 'api', 'key')" class="row" @click="router.push('/providers')">
            <span class="ri on"><CoomiIcon name="key" :size="17" /></span>
            <span class="rt">
              <span class="rmain">模型与提供商</span>
              <span class="rsub">可自定义提供商</span>
            </span>
            <span class="rside mono">{{ config.currentModel || '未配置' }}</span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>

          <button v-if="matches('模型', '快速切换', 'model')" class="row" @click="togglePanel('modelQuick')">
            <span class="ri"><CoomiIcon name="cpu" :size="17" /></span>
            <span class="rt">
              <span class="rmain">快速切换模型</span>
              <span class="rsub">在已配置的 {{ modelRows.length }} 个模型间切换</span>
            </span>
            <CoomiIcon name="chevronDown" :size="15" class="arw" :class="{ flip: openPanels.modelQuick }" />
          </button>
          <div v-if="openPanels.modelQuick" class="subpanel model-list">
            <p v-if="modelRows.length === 0" class="empty">还没有可用模型，请先进入「模型与提供商」配置。</p>
            <button v-for="r in modelRows" :key="r.key" class="row subrow" @click="session.selectModel(r.providerId, r.model)">
              <span class="rt">
                <span class="rmain mono">{{ r.model }}</span>
                <span class="rsub">{{ r.provider }}</span>
              </span>
              <CoomiIcon v-if="isCurrent(r.providerId, r.model)" name="check" :size="17" class="tick" />
            </button>
          </div>

          <button v-if="matches('超载', 'overload', '模型')" id="overload-model" class="row" @click="togglePanel('overload')">
            <span class="ri"><CoomiIcon name="bolt" :size="17" /></span>
            <span class="rt">
              <span class="rmain">超载模式检查模型</span>
              <span class="rsub">{{ config.berserkModel || '未配置（超载模式将提示先选择模型）' }}</span>
            </span>
            <CoomiIcon name="chevronDown" :size="15" class="arw" :class="{ flip: openPanels.overload }" />
          </button>
          <div v-if="openPanels.overload" class="subpanel model-list">
            <p v-if="modelRows.length === 0" class="empty">还没有可用模型，先配置 Provider。</p>
            <button v-for="r in modelRows" :key="'bk-' + r.key" class="row subrow" @click="config.setBerserkModel(r.providerId + ':' + r.model)">
              <span class="rt">
                <span class="rmain mono">{{ r.model }}</span>
                <span class="rsub">{{ r.provider }}</span>
              </span>
              <CoomiIcon v-if="config.berserkModel === r.providerId + ':' + r.model" name="check" :size="17" class="tick" />
            </button>
          </div>
        </div>
      </template>

      <template v-if="showChatPolicy">
        <p class="sec-label">权限、推理与上下文</p>
        <div class="group">
          <button class="row" @click="togglePanel('aiControls')">
            <span class="ri"><CoomiIcon name="shield" :size="17" /></span>
            <span class="rt">
              <span class="rmain">权限、推理与自动压缩策略</span>
              <span class="rsub">
                {{ PERMISSION_MODES.find(m => m.mode === config.permissionMode)?.label || config.permissionMode }} · 推理 {{ config.reasoningEffort }} · 上限 {{ config.maxToolRounds }}
              </span>
            </span>
            <CoomiIcon name="chevronDown" :size="15" class="arw" :class="{ flip: openPanels.aiControls }" />
          </button>
          <div v-if="openPanels.aiControls || isSearching" class="subpanel padded">
            <p class="sub-label">当前权限模式</p>
            <div class="mini-group">
              <button v-for="m in PERMISSION_MODES" :key="m.mode" class="row subrow" @click="session.setPermissionMode(m.mode)">
                <span class="ri" :class="{ on: config.permissionMode === m.mode }">
                  <CoomiIcon :name="MODE_ICON[m.mode]" :size="16" />
                </span>
                <span class="rt">
                  <span class="rmain">{{ m.label }}</span>
                  <span class="rsub">{{ m.desc }}</span>
                </span>
                <CoomiIcon v-if="config.permissionMode === m.mode" name="check" :size="16" class="tick" />
              </button>
            </div>
            <p class="sub-note">启动默认模式：{{ PERMISSION_MODES.find(m => m.mode === config.defaultPermissionMode)?.label }}</p>
            <div class="compact-options permission-defaults">
              <button v-for="m in PERMISSION_MODES" :key="`def-${m.mode}`" class="option" :class="{ selected: config.defaultPermissionMode === m.mode }" @click="config.setDefaultPermissionMode(m.mode)">{{ m.label }}</button>
            </div>

            <p class="sub-label">对话开关</p>
            <div class="mini-group">
              <button class="row subrow" @click="session.togglePlanMode()">
                <span class="ri" :class="{ on: config.planMode }"><CoomiIcon name="target" :size="16" /></span>
                <span class="rt"><span class="rmain">计划模式</span><span class="rsub">先给方案，你点头之后才动手</span></span>
                <span class="sw" :class="{ on: config.planMode }" />
              </button>
              <button class="row subrow" @click="toggleGlobalMemory">
                <span class="ri" :class="{ on: config.globalMemory }"><CoomiIcon name="clock" :size="16" /></span>
                <span class="rt">
                  <span class="rmain">全局会话记忆</span>
                  <span class="rsub" :class="{ err: !!gmError }">{{ gmError || (config.globalMemory ? '开启后可读取历史会话文件' : '已关闭：仅使用当前会话上下文') }}</span>
                </span>
                <span class="sw" :class="{ on: config.globalMemory }" />
              </button>
            </div>

            <p class="sub-label">推理强度</p>
            <ReasoningEffortSlider
              compact
              :model-value="config.reasoningEffort"
              :options="reasoningOptions"
              @update:model-value="session.setReasoningEffort($event)"
            />

            <p class="sub-label">工具调用上限</p>
            <div class="compact-options rounds">
              <button v-for="rounds in [192, 256, 512]" :key="rounds" class="option" :class="{ selected: config.maxToolRounds === rounds }" @click="session.setMaxToolRounds(rounds)">{{ rounds }}</button>
            </div>

            <div class="compaction-wrap"><AutoCompactionSettings /></div>
          </div>
        </div>
      </template>

      <template v-if="showChatPersona">
        <p class="sec-label">个性与快捷指令</p>
        <div class="group">
          <button v-if="matches('身份', '定位', 'persona', '提示词')" class="row" @click="router.push('/persona')">
            <span class="ri" :class="{ on: config.customPrompt.trim() !== '' }"><CoomiIcon name="sparkle" :size="17" /></span>
            <span class="rt">
              <span class="rmain">定制身份定位</span>
              <span class="rsub">{{ config.customPrompt.trim() ? '已配置，置于系统提示词最前生效' : '未设置，让 AI 认知自己的身份与定位' }}</span>
            </span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('快捷指令', 'quick')" class="row" @click="router.push('/quick-commands')">
            <span class="ri"><CoomiIcon name="bolt" :size="17" /></span>
            <span class="rt"><span class="rmain">新会话快捷指令</span><span class="rsub">四条指令、多套方案与恢复默认</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <!-- ════════════════════ Tab 2：能力 ════════════════════ -->
      <template v-if="showCapExt">
        <p class="sec-label">拓展与自动化</p>
        <div class="group">
          <button v-if="matches('拓展', '能力', 'mcp', 'skill', '联网', '广场')" class="row" @click="router.push('/catalog')">
            <span class="ri on"><CoomiIcon name="cube" :size="17" /></span>
            <span class="rt"><span class="rmain">拓展中心（MCP / Skills / 联网）</span><span class="rsub">管理内置工作台、MCP Server 与技能插件</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('工作流', 'workflow')" class="row" @click="router.push('/workflows')">
            <span class="ri"><CoomiIcon name="bolt" :size="17" /></span>
            <span class="rt"><span class="rmain">自动化工作流</span><span class="rsub">编排定时与条件触发的多步任务</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('钩子', 'hook')" class="row" @click="router.push('/hooks')">
            <span class="ri"><CoomiIcon name="plug" :size="17" /></span>
            <span class="rt"><span class="rmain">钩子（Hooks）</span><span class="rsub">在工具执行前后挂载自定义脚本</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <template v-if="showCapStudio">
        <p class="sec-label">工作台与内容</p>
        <div class="group">
          <button v-if="matches('工作室', 'studio', '工作台')" class="row" @click="router.push('/studio')">
            <span class="ri"><CoomiIcon name="sparkle" :size="17" /></span>
            <span class="rt"><span class="rmain">AI 工作室 · 预览</span><span class="rsub">创建与管理多角色 AI 助手</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('协同', 'collab', '工作台')" class="row" @click="router.push('/collab')">
            <span class="ri"><CoomiIcon name="team" :size="17" /></span>
            <span class="rt"><span class="rmain">协同工作台 · 预览</span><span class="rsub">多智能体并行协同调度</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('群聊', 'im')" class="row" @click="router.push('/im')">
            <span class="ri"><CoomiIcon name="chat" :size="17" /></span>
            <span class="rt"><span class="rmain">群聊</span><span class="rsub">多成员群聊讨论室</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('浏览器', 'browser')" class="row" @click="router.push('/browser')">
            <span class="ri"><CoomiIcon name="globe" :size="17" /></span>
            <span class="rt"><span class="rmain">浏览器</span><span class="rsub">内置网页浏览与交互</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('提示词', 'prompt')" class="row" @click="router.push('/prompts')">
            <span class="ri"><CoomiIcon name="pencil" :size="17" /></span>
            <span class="rt"><span class="rmain">提示词库</span><span class="rsub">分类管理、搜索编辑与一键填入</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('笔记', 'note')" class="row" @click="router.push('/notes')">
            <span class="ri"><CoomiIcon name="notebook" :size="17" /></span>
            <span class="rt"><span class="rmain">笔记</span><span class="rsub">随手记录与 AI 共编文档</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <template v-if="showCapLife">
        <p class="sec-label">数字生命体</p>
        <div class="group">
          <button v-if="matches('生命体', '数字生命体', 'life')" class="row" @click="router.push('/life')">
            <span class="ri" :class="{ on: config.digitalLifeEnabled }"><CoomiIcon name="lifeRings" :size="17" /></span>
            <span class="rt"><span class="rmain">数字生命体</span><span class="rsub">{{ config.digitalLifeEnabled ? '已开启 · 主动陪伴与独立记忆' : '人格、节律与主动消息配置' }}</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('生命体', '记忆库')" class="row" @click="router.push('/life/memory')">
            <span class="ri"><CoomiIcon name="memory" :size="17" /></span>
            <span class="rt"><span class="rmain">生命体记忆库</span><span class="rsub">查看与管理长期印象与记忆条目</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('生命体', '日记', '心情', 'journal')" class="row" @click="router.push('/life/journal')">
            <span class="ri"><CoomiIcon name="notebook" :size="17" /></span>
            <span class="rt"><span class="rmain">心情日记</span><span class="rsub">浏览生命体自动记录的每日随笔</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <!-- ════════════════════ Tab 3：运行 ════════════════════ -->
      <template v-if="showRunEngine">
        <p class="sec-label">引擎与运行环境</p>
        <div class="group">
          <button v-if="matches('引擎', 'proot', 'linux', 'runtime', '主机')" class="row" @click="router.push('/runtime')">
            <span class="ri" :class="{ on: connection.isOpen }"><CoomiIcon name="cpu" :size="17" /></span>
            <span class="rt"><span class="rmain">引擎与 ProotLinux 运行环境</span><span class="rsub">查看引擎状态、端口与内置 Ubuntu 运行时</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <div v-if="hasAndroidBridge && matches('引擎', '重启', '停止', '日志', '主机')" class="engine-bar">
            <button type="button" class="eng-btn primary" :disabled="isDemo" @click="callNative('restartEngine', '仅支持本机引擎')">
              <CoomiIcon name="refresh" :size="14" /><span>重启引擎</span>
            </button>
            <button type="button" class="eng-btn danger" :disabled="isDemo" @click="callNative('stopEngine', '仅支持本机引擎')">
              <CoomiIcon name="stop" :size="14" /><span>停止引擎</span>
            </button>
            <button type="button" class="eng-btn" @click="openEngineLogs">
              <CoomiIcon name="fileRead" :size="14" /><span>引擎日志</span>
            </button>
          </div>
        </div>
      </template>

      <template v-if="showRunDev">
        <p class="sec-label">终端与连接</p>
        <div class="group">
          <button v-if="hasAndroidBridge && matches('终端', 'termux', 'shell')" class="row" @click="callNative('openTerminal')">
            <span class="ri"><CoomiIcon name="terminal" :size="17" /></span>
            <span class="rt"><span class="rmain">打开 Termux 终端</span><span class="rsub">进入本机 Linux Shell 调试环境</span></span>
            <CoomiIcon name="external" :size="15" class="arw" />
          </button>
          <button v-if="hasAndroidBridge && matches('tui', '终端')" class="row" @click="callNative('openTui')">
            <span class="ri"><CoomiIcon name="terminal" :size="17" /></span>
            <span class="rt"><span class="rmain">打开 Coomi TUI</span><span class="rsub">在终端中运行交互式命令行助手</span></span>
            <CoomiIcon name="external" :size="15" class="arw" />
          </button>
          <button v-if="hasAndroidBridge && matches('webui', '浏览器', '外部')" class="row" @click="callNative('openWebUiExternal')">
            <span class="ri"><CoomiIcon name="globe" :size="17" /></span>
            <span class="rt"><span class="rmain">在系统浏览器打开 WebUI</span><span class="rsub">使用本机 loopback 地址与令牌访问</span></span>
            <CoomiIcon name="external" :size="15" class="arw" />
          </button>
          <button v-if="matches('连接', '重试', '并发', 'websocket')" class="row" @click="togglePanel('connection')">
            <span class="ri"><CoomiIcon name="link" :size="17" /></span>
            <span class="rt"><span class="rmain">连接、重试与并发策略</span><span class="rsub">模型重试 {{ config.connectionSettings.providerRetryCount }} 次 · 并发 {{ config.connectionSettings.maxConcurrentTasks }}</span></span>
            <CoomiIcon name="chevronDown" :size="15" class="arw" :class="{ flip: openPanels.connection }" />
          </button>
          <div v-if="openPanels.connection || (isSearching && matches('连接', '重试', '并发', 'websocket'))" class="subpanel numeric-settings">
            <label class="number-row">
              <span class="rt"><span class="rmain">模型重试次数</span><span class="rsub">瞬时网络/上游故障，0 为禁用</span></span>
              <input v-model.number="connectionDraft.providerRetryCount" type="number" min="0" max="10" step="1" inputmode="numeric" />
            </label>
            <label class="number-row">
              <span class="rt"><span class="rmain">会话并发数</span><span class="rsub">重启引擎后生效（1 - 20）</span></span>
              <input v-model.number="connectionDraft.maxConcurrentTasks" type="number" min="1" max="20" step="1" inputmode="numeric" />
            </label>
            <label class="number-row">
              <span class="rt"><span class="rmain">WebSocket 重连次数</span><span class="rsub">断线后自动重连上限（0 - 100）</span></span>
              <input v-model.number="connectionDraft.wsRetryCount" type="number" min="0" max="100" step="1" inputmode="numeric" />
            </label>
            <label class="number-row">
              <span class="rt"><span class="rmain">首次重连间隔（秒）</span><span class="rsub">0.5 - 60 秒</span></span>
              <input v-model.number="reconnectInitialSeconds" type="number" min="0.5" max="60" step="0.5" inputmode="decimal" />
            </label>
            <label class="number-row">
              <span class="rt"><span class="rmain">最大重连间隔（秒）</span><span class="rsub">1 - 120 秒</span></span>
              <input v-model.number="reconnectMaxSeconds" type="number" min="1" max="120" step="0.5" inputmode="decimal" />
            </label>
            <div class="settings-actions">
              <span class="save-state" :class="{ err: !!connectionError }">{{ connectionError || (connectionSaved ? '已保存并重新连接' : '') }}</span>
              <button class="text-action" type="button" @click="resetConnectionSettings">恢复默认</button>
              <button class="primary-action" type="button" @click="saveConnectionSettings">保存</button>
            </div>
          </div>
          <button v-if="matches('迭代', '自定义迭代')" class="row" @click="router.push('/custom-iteration')">
            <span class="ri"><CoomiIcon name="wrench" :size="17" /></span>
            <span class="rt"><span class="rmain">自定义迭代</span><span class="rsub">定制与构建工作流扩展</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <template v-if="showRunData">
        <p class="sec-label">备份与数据</p>
        <div class="group">
          <button v-if="hasAndroidBridge && matches('备份', '导入')" class="row" @click="callNative('openBackup')">
            <span class="ri on"><CoomiIcon name="download" :size="17" /></span>
            <span class="rt"><span class="rmain">备份与导入</span><span class="rsub">本地整包备份、自动定时备份与迁移恢复</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('会话', '历史', 'sessions')" class="row" @click="router.push('/sessions')">
            <span class="ri"><CoomiIcon name="chat" :size="17" /></span>
            <span class="rt"><span class="rmain">会话历史</span><span class="rsub">检索、管理与导出全部对话记录</span></span>
            <span class="rside">{{ sessions.metas.length }}</span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('记忆', 'memory')" class="row" @click="router.push('/memory')">
            <span class="ri"><CoomiIcon name="memory" :size="17" /></span>
            <span class="rt"><span class="rmain">持久记忆</span><span class="rsub">管理跨会话长期偏好与项目上下文</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <template v-if="showRunOps">
        <p class="sec-label">版本与运维工具</p>
        <div class="ops-grid">
          <button
            v-for="item in opsShortcuts.filter(s => matches(...s.terms))"
            :key="item.path"
            class="ops-tile"
            @click="router.push(item.path)"
          >
            <span class="ri"><CoomiIcon :name="item.icon" :size="17" /></span>
            <span class="rt">
              <span class="rmain">{{ item.label }}</span>
              <span class="rsub">{{ item.desc }}</span>
            </span>
          </button>
        </div>
      </template>

      <!-- ════════════════════ Tab 4：应用 ════════════════════ -->
      <template v-if="showAppUi">
        <p class="sec-label">外观与交互</p>
        <div class="group">
          <button v-if="matches('外观', '主题', '颜色', '背景')" class="row" @click="router.push('/appearance')">
            <span class="ri on"><CoomiIcon name="sun" :size="17" /></span>
            <span class="rt"><span class="rmain">主题与外观</span><span class="rsub">预设主题、字号比例与界面风格</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="hasAndroidBridge && matches('外观', '自定义', '背景', '颜色')" class="row" @click="callNative('openAppearanceSettings')">
            <span class="ri"><CoomiIcon name="sparkle" :size="17" /></span>
            <span class="rt"><span class="rmain">高级外观定制（原生背景/配色）</span><span class="rsub">上传聊天背景图、调色板与原生状态栏配色</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('动画', '性能')" class="row" @click="config.setAllAnimationsOff(!config.allAnimationsOff)">
            <span class="ri" :class="{ on: !config.allAnimationsOff }"><CoomiIcon name="play" :size="17" /></span>
            <span class="rt">
              <span class="rmain">关闭所有动画</span>
              <span class="rsub">禁用全部过渡、箱庭 3D 倾斜与工具展开动画</span>
            </span>
            <span class="sw" :class="{ on: config.allAnimationsOff }" />
          </button>
          <button v-if="matches('动画', '发送')" class="row" :disabled="config.allAnimationsOff" :class="{ 'row-disabled': config.allAnimationsOff }" @click="config.setSendMorphAnimation(!config.sendMorphAnimation)">
            <span class="ri" :class="{ on: config.sendMorphAnimation && !config.allAnimationsOff }"><CoomiIcon name="sparkle" :size="17" /></span>
            <span class="rt"><span class="rmain">发送与工具动画</span><span class="rsub">发送光效与工具卡片展开/收回补间</span></span>
            <span class="sw" :class="{ on: config.sendMorphAnimation && !config.allAnimationsOff }" />
          </button>
          <button v-if="matches('极简', '紧凑')" class="row" @click="config.setMinimalUi(!config.minimalUi)">
            <span class="ri" :class="{ on: config.minimalUi }"><CoomiIcon name="terminal" :size="17" /></span>
            <span class="rt"><span class="rmain">极简界面模式</span><span class="rsub">紧凑布局与轻量工具块折叠</span></span>
            <span class="sw" :class="{ on: config.minimalUi }" />
          </button>
          <button v-if="matches('瀑布流', '卡片', '底框', '边框', '外观')" class="row" @click="config.setWaterfallCardFrame(!config.waterfallCardFrame)">
            <span class="ri" :class="{ on: config.waterfallCardFrame }"><CoomiIcon name="chat" :size="17" /></span>
            <span class="rt">
              <span class="rmain">会话瀑布流卡片底框</span>
              <span class="rsub">{{ config.waterfallCardFrame ? '开启：AI 回复带卡片底框' : '关闭：AI 回复无底框直出' }}</span>
            </span>
            <span class="sw" :class="{ on: config.waterfallCardFrame }" />
          </button>
          <template v-if="nativeTts && matches('语音', '朗读', 'tts', '语速')">
            <button class="row" @click="config.setTtsAutoRead(!config.ttsAutoRead)">
              <span class="ri" :class="{ on: config.ttsAutoRead }"><CoomiIcon name="play" :size="17" /></span>
              <span class="rt"><span class="rmain">AI 回复自动朗读</span><span class="rsub">{{ config.ttsAutoRead ? '收到新回复后自动朗读' : '关闭自动朗读' }}</span></span>
              <span class="sw" :class="{ on: config.ttsAutoRead }" />
            </button>
            <div class="row slider-row">
              <span class="ri"><CoomiIcon name="tachometer" :size="17" /></span>
              <span class="rt"><span class="rmain">朗读语速 {{ config.ttsRate.toFixed(1) }}x</span><span class="rsub">0.5 - 2.0 倍</span></span>
              <input
                type="range" min="0.5" max="2" step="0.1"
                :value="config.ttsRate"
                class="slider" aria-label="朗读语速"
                @input="config.setTtsRate(Number(($event.target as HTMLInputElement).value))"
              />
            </div>
          </template>
        </div>
      </template>

      <template v-if="showAppPerms">
        <p class="sec-label">系统权限与通知</p>
        <div class="group">
          <button v-if="hasAndroidBridge && matches('权限', '通知', '电池', '自启动', '悬浮窗')" class="row" @click="callNative('openPermissions')">
            <span class="ri"><CoomiIcon name="shield" :size="17" /></span>
            <span class="rt"><span class="rmain">系统权限引导</span><span class="rsub">通知、保活与悬浮窗权限</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="hasAndroidBridge && matches('存储', '文件权限')" class="row" @click="callNative('openStorageSettings')">
            <span class="ri"><CoomiIcon name="folder" :size="17" /></span>
            <span class="rt"><span class="rmain">手机存储权限</span><span class="rsub">授权访问手机所有文件目录</span></span>
            <CoomiIcon name="external" :size="15" class="arw" />
          </button>
          <button v-if="taskNotifySupported && matches('通知', '任务')" class="row" @click="toggleTaskNotify">
            <span class="ri" :class="{ on: taskNotifyEnabled }"><CoomiIcon name="clock" :size="17" /></span>
            <span class="rt"><span class="rmain">任务完成通知</span><span class="rsub">{{ taskNotifyEnabled ? '后台任务完成时发送通知栏提醒' : '已关闭：后台任务完成不发送通知' }}</span></span>
            <span class="sw" :class="{ on: taskNotifyEnabled }" />
          </button>
        </div>
      </template>

      <template v-if="showAppPrivacy">
        <p class="sec-label">维护与统计</p>
        <div class="group">
          <button v-if="matches('用量', 'token', '统计')" class="row" @click="router.push('/usage')">
            <span class="ri"><CoomiIcon name="tachometer" :size="17" /></span>
            <span class="rt"><span class="rmain">用量统计</span><span class="rsub">按模型与日期统计 Token 消耗</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="matches('清理', '维护', '缓存')" class="row" @click="router.push('/maintenance')">
            <span class="ri"><CoomiIcon name="broom" :size="17" /></span>
            <span class="rt"><span class="rmain">清理维护</span><span class="rsub">清理缓存、日志与临时文件</span></span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <template v-if="showAppAbout">
        <p class="sec-label">更新与关于</p>
        <div class="group">
          <button v-if="matches('更新', '版本', 'update')" class="row" @click="router.push('/updates')">
            <span class="ri on"><CoomiIcon name="refresh" :size="17" /></span>
            <span class="rt"><span class="rmain">检查更新</span><span class="rsub">正式版与测试版通道管理</span></span>
            <span class="rside mono">v{{ appVersionName }}</span>
            <CoomiIcon name="chevronRight" :size="15" class="arw" />
          </button>
          <button v-if="hasAndroidBridge && matches('应用信息', '关于', '系统设置')" class="row" @click="callNative('openAppInfo')">
            <span class="ri"><CoomiIcon name="phone" :size="17" /></span>
            <span class="rt"><span class="rmain">系统应用信息</span><span class="rsub">前往 Android 应用详情页</span></span>
            <CoomiIcon name="external" :size="15" class="arw" />
          </button>
        </div>
      </template>

      <footer class="foot">
        <span class="conn" :class="{ on: connection.isOpen }"><i />{{ connection.label }}</span>
        <span class="sid">{{ session.sessionId }}</span>
      </footer>
    </main>

    <!-- 引擎日志弹窗 -->
    <div v-if="logModalOpen" class="modal-backdrop" @click.self="logModalOpen = false">
      <div class="modal-card" role="dialog" aria-label="引擎日志">
        <div class="modal-head">
          <span>引擎最近日志</span>
          <div class="modal-ops">
            <button type="button" class="text-action" @click="copyTextSafe(engineLogText, '引擎日志')">复制</button>
            <button type="button" class="text-action" @click="logModalOpen = false">关闭</button>
          </div>
        </div>
        <pre class="log-pre">{{ engineLogText }}</pre>
      </div>
    </div>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--page);
}

/* 完全不透明实底固定头部（杜绝标题与正文滚动重叠混乱） */
.settings-head {
  flex-shrink: 0;
  background: var(--bg);
  border-bottom: 1px solid var(--border);
  z-index: 10;
}
.settings-head :deep(.bar) {
  border-bottom: 0;
}

.head-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 9px;
  border-radius: var(--r-pill);
  background: var(--fill);
  color: var(--text-3);
  font-family: var(--font-mono);
  font-size: 11.5px;
  font-weight: 550;
}
.head-status i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--text-3);
}
.head-status.on i {
  background: var(--ok);
}
.settings-head .icon-btn.active {
  background: var(--blue-soft);
  color: var(--blue);
}

.search-wrap {
  padding: 2px 12px 10px;
  background: var(--bg);
}
.search {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 38px;
  padding: 0 11px;
  border-radius: var(--r-md);
  background: var(--fill);
  border: 1px solid var(--border);
  color: var(--text-3);
}
.search:focus-within {
  border-color: var(--blue-border);
  background: var(--bg);
}
.search input {
  flex: 1;
  min-width: 0;
  min-height: 36px;
  padding: 6px 0;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: 14px;
  outline: none;
}
.search input::placeholder { color: var(--text-3); }
.search input::-webkit-search-cancel-button { display: none; }
.clear {
  display: grid;
  place-items: center;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--border-strong);
  color: #fff;
}

/* 实底顶部 4 分类导航标签 + 平滑滑动指示条 */
.nav-tabs {
  position: relative;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  background: var(--bg);
  padding: 0 6px;
}
.nav-tab {
  position: relative;
  height: 40px;
  font-size: 14px;
  font-weight: 550;
  color: var(--text-2);
  transition: color .18s ease;
}
.nav-tab.on {
  color: var(--blue);
  font-weight: 650;
}
.nav-indicator {
  position: absolute;
  left: 6px;
  bottom: 0;
  width: calc((100% - 12px) / 4);
  height: 2.5px;
  transition: transform .24s cubic-bezier(.22, 1, .36, 1);
  pointer-events: none;
}
.nav-indicator::after {
  content: '';
  display: block;
  width: 28px;
  height: 100%;
  margin: 0 auto;
  border-radius: 2px;
  background: var(--blue);
}

.search-scope {
  padding: 0 14px 10px;
  font-size: 12px;
  color: var(--text-3);
  background: var(--bg);
}

/* 独立滚动正文区：与顶栏完全物理分离 */
.body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 12px calc(var(--safe-bottom) + 28px);
}

.toast-inline {
  margin: 0 0 10px;
  padding: 8px 12px;
  border-radius: var(--r-sm);
  background: var(--blue-soft);
  color: var(--blue);
  font-size: 12.5px;
  font-weight: 550;
}
.no-hit {
  margin: 44px 0;
  text-align: center;
  font-size: 13.5px;
  color: var(--text-3);
}

.sec-label {
  margin: 16px 4px 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-3);
}
.body > .sec-label:first-child,
.toast-inline + .sec-label {
  margin-top: 4px;
}

.group {
  border-radius: var(--r-card);
  background: var(--bg);
  box-shadow: var(--shadow-1);
  overflow: hidden;
}

.row {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
  min-height: 54px;
  padding: 10px 14px;
  text-align: left;
  background: var(--bg);
}
.row + .row, .subpanel + .row, .engine-bar + .row {
  border-top: 1px solid var(--border);
}
:root:not([data-all-animations-off]) .row:active {
  background: var(--fill);
}
.row-disabled {
  opacity: .45;
  pointer-events: none;
}

.ri {
  display: grid;
  place-items: center;
  flex-shrink: 0;
  width: 32px;
  height: 32px;
  border-radius: var(--r-sm);
  background: var(--fill-strong);
  color: var(--text-2);
}
.ri.on {
  background: var(--blue-soft);
  color: var(--blue);
}
.rt {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.rmain {
  font-size: 14.5px;
  font-weight: 550;
  color: var(--text);
}
.rmain.mono {
  font-family: var(--font-mono);
  font-size: 13px;
  word-break: break-all;
}
.rsub {
  font-size: 12px;
  line-height: 1.45;
  color: var(--text-3);
}
.rsub.err { color: var(--danger); }
.rside {
  flex-shrink: 0;
  max-width: 38vw;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
  color: var(--text-3);
}
.rside.mono {
  font-family: var(--font-mono);
  font-size: 12px;
}
.tick { flex-shrink: 0; color: var(--blue); }
.arw { flex-shrink: 0; color: var(--text-3); transition: transform .18s ease; }
.arw.flip { transform: rotate(180deg); }

/* 紧凑 2×2 版本与运维快捷宫格 */
.ops-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.ops-tile {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 58px;
  padding: 10px 12px;
  border-radius: var(--r-card);
  background: var(--bg);
  box-shadow: var(--shadow-1);
  text-align: left;
  transition: background .14s ease;
}
:root:not([data-all-animations-off]) .ops-tile:active {
  background: var(--fill);
}

.engine-bar {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  padding: 10px 14px;
  border-top: 1px solid var(--border);
  background: var(--fill);
}
.eng-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  min-height: 36px;
  padding: 0 8px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border);
  background: var(--bg);
  color: var(--text);
  font-size: 12.5px;
  font-weight: 600;
}
.eng-btn.primary { background: var(--blue-soft); border-color: var(--blue-border); color: var(--blue); }
.eng-btn.danger { background: var(--danger-soft); border-color: var(--danger-border); color: var(--danger); }
.eng-btn:disabled { opacity: .45; }

.subpanel { border-top: 1px solid var(--border); background: var(--page); }
.subpanel.padded { padding: 10px 12px 12px; }
.subpanel.model-list { max-height: min(38vh, 320px); overflow-y: auto; }
.subrow { background: var(--bg); min-height: 48px; }
.mini-group { border-radius: var(--r-md); overflow: hidden; border: 1px solid var(--border); background: var(--bg); }
.sub-label { margin: 12px 4px 6px; font-size: 11.5px; font-weight: 600; color: var(--text-3); }
.sub-label:first-child { margin-top: 2px; }
.sub-note { margin: 6px 4px 4px; font-size: 11.5px; color: var(--text-3); }

.compact-options {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 4px;
  padding: 4px;
  border-radius: var(--r-md);
  background: var(--bg);
  border: 1px solid var(--border);
}
.compact-options.permission-defaults { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.compact-options.rounds { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.option { min-width: 0; height: 34px; padding: 0 4px; border-radius: var(--r-sm); background: transparent; color: var(--text-2); font-size: 12.5px; }
.option.selected { background: var(--blue-soft); color: var(--blue); font-weight: 650; }
.compaction-wrap { margin-top: 10px; }

.number-row { display: flex; align-items: center; gap: 12px; min-height: 58px; padding: 8px 14px; background: var(--bg); }
.number-row + .number-row { border-top: 1px solid var(--border); }
.number-row input {
  width: 86px;
  height: 36px;
  padding: 0 8px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--page);
  color: var(--text);
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.settings-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 48px;
  padding: 8px 14px;
  border-top: 1px solid var(--border);
  background: var(--bg);
}
.save-state { flex: 1; min-width: 0; font-size: 12px; color: var(--ok); }
.save-state.err { color: var(--danger); }
.text-action, .primary-action { height: 32px; padding: 0 12px; border-radius: var(--r-sm); font-size: 12.5px; font-weight: 600; }
.text-action { color: var(--text-2); background: var(--fill); }
.primary-action { color: #fff; background: var(--blue); }

.empty { padding: 14px; font-size: 13px; color: var(--text-3); }
.sw {
  position: relative;
  flex-shrink: 0;
  width: 44px;
  height: 26px;
  border-radius: var(--r-pill);
  background: var(--border-strong);
  transition: background .2s;
}
.sw::after {
  content: '';
  position: absolute;
  top: 2.5px;
  left: 2.5px;
  width: 21px;
  height: 21px;
  border-radius: 50%;
  background: #fff;
  box-shadow: var(--shadow-1);
  transition: transform .2s;
}
.sw.on { background: var(--blue); }
.sw.on::after { transform: translateX(18px); }

.slider-row { min-height: 60px; }
.slider { flex-shrink: 0; width: 112px; height: 26px; accent-color: var(--blue); }

.foot { display: flex; align-items: center; justify-content: center; gap: 9px; margin-top: 24px; }
.conn { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-3); }
.conn i { width: 6px; height: 6px; border-radius: 50%; background: var(--text-3); }
.conn.on i { background: var(--ok); }
.sid { max-width: 45vw; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-family: var(--font-mono); font-size: 11.5px; color: var(--text-3); }

.modal-backdrop {
  position: fixed;
  inset: 0;
  z-index: 90;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  background: rgba(17, 22, 31, .45);
  padding: 12px 12px calc(12px + var(--safe-bottom));
}
.modal-card {
  width: 100%;
  max-width: 640px;
  max-height: 76vh;
  display: flex;
  flex-direction: column;
  border-radius: var(--r-card);
  background: var(--bg);
  box-shadow: var(--shadow-2);
  overflow: hidden;
}
.modal-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 14px;
  border-bottom: 1px solid var(--border);
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text);
}
.modal-ops { display: flex; gap: 8px; }
.log-pre {
  flex: 1;
  min-height: 0;
  overflow: auto;
  margin: 0;
  padding: 12px;
  background: var(--code-bg);
  color: var(--code-text);
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
}
.log-pre::-webkit-scrollbar-track { margin: 8px 0 14px; }
</style>
