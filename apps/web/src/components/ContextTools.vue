<script setup lang="ts">
/**
 * 右上角扇形快捷工具带与联动工具卡片：
 * - 锚点：40px 圆形按钮内嵌纯图形彩色分段用量环（无中心数字/横杠），展开后中心切换关闭符；
 * - 扇面：一体化柔光玻璃扇盘（平滑径向过渡、极细同心参考弧、轻柔边缘流光、错峰展开动效、圆润多彩选中态）；
 * - 卡片：16px 标准圆角、左右严格 12px 对齐、克制清晰标题头 + 「全屏 / 扇面」双模平滑切换；
 * - 交互：遮罩置入同层最底层杜绝遮挡关闭键，完整接入物理返回栈与抽屉避让。
 */
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import { useSessionsStore } from '@/stores/sessions'
import { useConfigStore } from '@/stores/config'
import { registerOverlay, unregisterOverlay } from '@/bridge/overlayStack'
import { formatCwdShort } from '@/utils/folderPicker'
import CoomiIcon from './CoomiIcon.vue'
import PromptLibrary from './PromptLibrary.vue'
import NoteLibrary from './NoteLibrary.vue'
import ContextRing from './ContextRing.vue'

const props = defineProps<{ floating?: boolean; usagePercent: number }>()
const emit = defineEmits<{ open: []; search: [] }>()

const session = useSessionStore()
const sessions = useSessionsStore()
const config = useConfigStore()
const route = useRoute()

interface ToolDef {
  id: 'version' | 'notes' | 'files' | 'floating' | 'prompts' | 'auxiliary' | 'memory' | 'usage'
  label: string
  short: string
  icon: string
  accent: string
  hint: string
}

const tools: readonly ToolDef[] = [
  { id: 'version', label: '版本工具', short: '版本', icon: 'git', accent: '#7c5dfa', hint: 'Git · 还原 · 运维' },
  { id: 'notes', label: '笔记本', short: '笔记', icon: 'notebook', accent: '#12a37a', hint: '随手记录与引用' },
  { id: 'files', label: '文件管理', short: '文件', icon: 'folder', accent: '#2d61c6', hint: '浏览与管理工作区' },
  { id: 'floating', label: '悬浮小窗', short: '小窗', icon: 'floatingWindow', accent: '#0ea5e9', hint: '跨应用常驻小窗' },
  { id: 'prompts', label: '提示词库', short: '提示', icon: 'pencil', accent: '#e68a2e', hint: '模板一键填入' },
  { id: 'auxiliary', label: '辅助会话', short: '辅助', icon: 'chat', accent: '#06a6c9', hint: '并行分支子对话' },
  { id: 'memory', label: '持久记忆', short: '记忆', icon: 'memory', accent: '#e05780', hint: '跨会话长期沉淀' },
  { id: 'usage', label: '上下文用量', short: '用量', icon: 'tachometer', accent: '#2d61c6', hint: '窗口构成与计费' },
] as const

type Tool = ToolDef['id']

const versionViews = {
  git: defineAsyncComponent(() => import('@/views/GitPanelView.vue')),
  restore: defineAsyncComponent(() => import('@/views/RestoreView.vue')),
  ops: defineAsyncComponent(() => import('@/views/OpsView.vue')),
  data: defineAsyncComponent(() => import('@/views/DataView.vue')),
}
const AuxiliaryChat = defineAsyncComponent(() => import('./AuxiliaryChat.vue'))
const FileManager = defineAsyncComponent(() => import('@/views/FileManagerView.vue'))
const MemoryView = defineAsyncComponent(() => import('@/views/MemoryView.vue'))

const versionTabs = [
  { id: 'git', label: 'Git' },
  { id: 'restore', label: '还原' },
  { id: 'ops', label: '运维' },
  { id: 'data', label: '数据' },
] as const

const version = ref<keyof typeof versionViews>('git')
const opened = ref(false)
const active = ref<Tool | null>(null)
const expanded = ref(false)
const anchor = ref<HTMLButtonElement | null>(null)
const closeAnchor = ref<HTMLButtonElement | null>(null)
const card = ref<HTMLElement | null>(null)
const railRef = ref<HTMLElement | null>(null)
const initialChild = ref('')
let mounted = true
let auxiliaryRequest = 0
let anchorObserver: ResizeObserver | null = null
let measureFrame = 0

const bounds = ref({ x: 360, y: 27, width: 390, height: 844 })

// 响应式扇面半径：标准手机 184px 留足触控热区与卡片标题宽度，小屏自动等比缩放。
const radius = computed(() => Math.max(146, Math.min(184, Math.round(bounds.value.width * 0.472))))
const notch = computed(() => radius.value + 8)
// 固定 25px 内孔半径，精准包住 40px（半径 20px）的圆形关闭锚点，保持均匀 5px 呼吸隙。
const coreHole = computed(() => 25)

// 卡片右缘严格对齐扇形右缘 (anchor-x)，消除卡片右侧超出扇盘的错位。
const cardGeom = computed(() => {
  const ax = bounds.value.x
  const ay = bounds.value.y
  const cardRight = ax
  const cardWidth = Math.max(220, Math.min(448, cardRight - 12))
  const cardLeft = Math.max(10, cardRight - cardWidth)
  const headingWidth = Math.max(120, cardWidth - notch.value)
  const cardHeight = Math.max(220, Math.min(760, bounds.value.height - ay - 12))
  return { cardLeft, cardWidth, cardHeight, headingWidth }
})

const activeTool = computed(() => tools.find(t => t.id === active.value) ?? null)
const title = computed(() => activeTool.value?.label ?? '')
const nativeFloating = computed(() => typeof window !== 'undefined' && typeof window.CoomiAndroid?.openFloatingWindow === 'function')

const auxChildren = computed(() => sessions.childrenOf(session.sessionId))
const auxCount = computed(() => auxChildren.value.length)
const auxRunning = computed(() => auxChildren.value.some(child => sessions.isRunning(child.id)))
const usageKnown = computed(() => (session.usage?.contextWindow ?? 0) > 0)
const usageTone = computed<'normal' | 'warn' | 'danger'>(() => {
  if (props.usagePercent >= 90) return 'danger'
  if (props.usagePercent >= 75) return 'warn'
  return 'normal'
})

const activeMetaText = computed(() => {
  if (active.value === 'files') return formatCwdShort(session.cwd || sessions.currentCwd || '', 18)
  if (active.value === 'auxiliary') {
    if (auxRunning.value) return `${auxCount.value} 个分支 · 运行中`
    return auxCount.value ? `${auxCount.value} 个分支` : ''
  }
  if (active.value === 'usage') {
    return usageKnown.value ? `已用 ${props.usagePercent}%` : ''
  }
  return ''
})

const overlayStyle = computed(() => ({
  '--anchor-x': `${bounds.value.x}px`,
  '--anchor-y': `${bounds.value.y}px`,
  '--orbit-radius': `${radius.value}px`,
  '--core-hole': `${coreHole.value}px`,
  '--notch': `${notch.value}px`,
  '--card-left': `${cardGeom.value.cardLeft}px`,
  '--card-width': `${cardGeom.value.cardWidth}px`,
  '--card-height': `${cardGeom.value.cardHeight}px`,
  '--heading-width': `${cardGeom.value.headingWidth}px`,
  '--active-accent': activeTool.value?.accent ?? 'var(--blue)',
}))

function measure() {
  const rect = anchor.value?.getBoundingClientRect()
  if (!rect || (rect.width === 0 && rect.height === 0)) return
  const viewport = window.visualViewport
  const next = {
    x: rect.x + rect.width / 2,
    y: rect.y + rect.height / 2,
    width: viewport?.width ?? innerWidth,
    height: (viewport?.height ?? innerHeight) + (viewport?.offsetTop ?? 0),
  }
  if (Object.keys(next).some(key => Math.abs(next[key as keyof typeof next] - bounds.value[key as keyof typeof next]) > 0.5)) {
    bounds.value = next
  }
}

function afterAncestorMotion(event: Event) {
  if (opened.value && event.target instanceof Element && anchor.value && event.target.contains(anchor.value)) measure()
}

function toggle() {
  auxiliaryRequest++
  if (opened.value) {
    closeOrbit()
    void nextTick(() => anchor.value?.focus())
  } else {
    measure()
    opened.value = true
    emit('open')
  }
}

function closeOrbit() {
  auxiliaryRequest++
  opened.value = false
  active.value = null
  expanded.value = false
  initialChild.value = ''
}

function closeCard() {
  active.value = null
  expanded.value = false
  initialChild.value = ''
}

function choose(id: Tool) {
  if (active.value === id) {
    closeCard()
    return
  }
  active.value = id
  initialChild.value = ''
}

function selectRailTool(id: Tool) {
  active.value = id
  initialChild.value = ''
  void scrollActiveRailIntoView()
}

async function scrollActiveRailIntoView() {
  await nextTick()
  const el = railRef.value?.querySelector<HTMLElement>('.rail-pill.selected')
  el?.scrollIntoView({ inline: 'center', block: 'nearest', behavior: 'smooth' })
}

function toggleExpanded() {
  if (!active.value) return
  expanded.value = !expanded.value
}

function onBackdropTap() {
  if (expanded.value) {
    closeOrbit()
  } else if (active.value) {
    closeCard()
  } else {
    closeOrbit()
  }
}

function keydown(event: KeyboardEvent) {
  if (event.key !== 'Escape' || !opened.value) return
  event.preventDefault()
  if (expanded.value) {
    expanded.value = false
  } else if (active.value) {
    closeCard()
    closeAnchor.value?.focus()
  } else {
    closeOrbit()
    void nextTick(() => anchor.value?.focus())
  }
}

function fill(text: string) {
  window.dispatchEvent(new CustomEvent('coomi:prefill-draft', { detail: { sessionId: session.sessionId, text } }))
  closeOrbit()
}

function showUsage() {
  active.value = 'usage'
}

function triggerSearch() {
  closeOrbit()
  emit('search')
}

function openFloating() {
  window.CoomiAndroid?.openFloatingWindow?.()
}

async function openAuxiliary(event: Event) {
  const detail = (event as CustomEvent<{ parentId: string; sessionId: string }>).detail
  if (!detail?.parentId || !detail.sessionId || props.floating) return
  const request = ++auxiliaryRequest
  if (session.sessionId !== detail.parentId) await session.openSession(detail.parentId)
  await nextTick()
  if (!mounted || props.floating || request !== auxiliaryRequest || session.sessionId !== detail.parentId) return
  measure()
  opened.value = true
  active.value = 'auxiliary'
  initialChild.value = detail.sessionId
  emit('open')
}

function openExternalTool(event: Event) {
  const detail = (event as CustomEvent<{ tool?: Tool; expanded?: boolean }>).detail
  if (!detail?.tool || props.floating) return
  if (!tools.some(t => t.id === detail.tool)) return
  measure()
  opened.value = true
  active.value = detail.tool
  expanded.value = Boolean(detail.expanded)
  emit('open')
}

function onDrawerState(event: Event) {
  if ((event as CustomEvent<{ open?: boolean }>).detail?.open && opened.value) {
    closeOrbit()
  }
}

watch(() => props.floating, floating => {
  if (floating) closeOrbit()
})
watch(() => route.name, name => {
  if (name !== 'chat') closeOrbit()
})
watch(opened, async value => {
  if (value) registerOverlay('context-orbit', closeOrbit)
  else unregisterOverlay('context-orbit')
  cancelAnimationFrame(measureFrame)
  if (!value) return
  await nextTick()
  if (!mounted || !opened.value) return
  measure()
  closeAnchor.value?.focus()
  const until = performance.now() + 400
  const followOpening = () => {
    if (!mounted || !opened.value) return
    measure()
    if (performance.now() < until) measureFrame = requestAnimationFrame(followOpening)
  }
  measureFrame = requestAnimationFrame(followOpening)
})
watch(() => session.sessionId, () => {
  active.value = null
  expanded.value = false
  initialChild.value = ''
})
watch(active, value => {
  if (value) {
    registerOverlay('context-tool-card', closeCard)
    if (expanded.value) void scrollActiveRailIntoView()
  } else {
    unregisterOverlay('context-tool-card')
  }
})
watch(expanded, value => {
  if (value) {
    registerOverlay('context-tool-expanded', () => { expanded.value = false })
    void scrollActiveRailIntoView()
  } else {
    unregisterOverlay('context-tool-expanded')
  }
})

onMounted(() => {
  measure()
  if (typeof ResizeObserver !== 'undefined' && anchor.value) {
    anchorObserver = new ResizeObserver(measure)
    anchorObserver.observe(anchor.value)
    const header = anchor.value.closest('header')
    if (header) anchorObserver.observe(header, { box: 'border-box' })
  }
  window.addEventListener('resize', measure)
  window.visualViewport?.addEventListener('resize', measure)
  window.visualViewport?.addEventListener('scroll', measure)
  document.addEventListener('keydown', keydown)
  document.addEventListener('transitionend', afterAncestorMotion, true)
  document.addEventListener('animationend', afterAncestorMotion, true)
  window.addEventListener('coomi:open-auxiliary', openAuxiliary)
  window.addEventListener('coomi:open-context-tool', openExternalTool)
  window.addEventListener('coomi:drawer-state', onDrawerState)
})
onBeforeUnmount(() => {
  mounted = false
  closeOrbit()
  cancelAnimationFrame(measureFrame)
  anchorObserver?.disconnect()
  anchorObserver = null
  window.removeEventListener('resize', measure)
  window.visualViewport?.removeEventListener('resize', measure)
  window.visualViewport?.removeEventListener('scroll', measure)
  document.removeEventListener('keydown', keydown)
  document.removeEventListener('transitionend', afterAncestorMotion, true)
  document.removeEventListener('animationend', afterAncestorMotion, true)
  window.removeEventListener('coomi:open-auxiliary', openAuxiliary)
  window.removeEventListener('coomi:open-context-tool', openExternalTool)
  window.removeEventListener('coomi:drawer-state', onDrawerState)
  unregisterOverlay('context-tool-expanded')
  unregisterOverlay('context-tool-card')
  unregisterOverlay('context-orbit')
})

// ── 极坐标扇面几何（图标与弧形扇区高亮严格同心对齐） ────────────────────
interface PolarCell {
  row: number
  distance: number
  angle: number
  inner: number
  outer: number
  start: number
  end: number
}

const ringMetrics = computed(() => {
  const R = radius.value
  const s = R / 184
  const r0 = coreHole.value
  const r1 = Math.round(86 * s)
  const r2 = Math.round(136 * s)
  const r3 = R - 1
  return { r0, r1, r2, r3 }
})

const polarLayout = computed<PolarCell[]>(() => {
  const { r0, r1, r2, r3 } = ringMetrics.value
  const outerDist = Math.round((r2 + r3) / 2)
  const midDist = Math.round((r1 + r2) / 2)
  const coreDist = Math.round((r0 + r1) / 2 + 4)
  const outerSpans: ReadonlyArray<[number, number, number]> = [
    [11.8, 1.2, 21.5],
    [33.75, 23.5, 44.0],
    [56.25, 46.0, 66.5],
    [78.2, 68.5, 88.8],
  ]
  const midSpans: ReadonlyArray<[number, number, number]> = [
    [15.5, 1.4, 28.8],
    [45.0, 31.2, 58.8],
    [74.5, 61.2, 88.6],
  ]
  return [
    ...outerSpans.map(([angle, start, end]) => ({
      row: 2,
      distance: outerDist,
      angle,
      inner: r2 + 1.5,
      outer: r3 - 1.5,
      start,
      end,
    })),
    ...midSpans.map(([angle, start, end]) => ({
      row: 1,
      distance: midDist,
      angle,
      inner: r1 + 1.5,
      outer: r2 - 1.5,
      start,
      end,
    })),
    { row: 0, distance: coreDist, angle: 45, inner: r0 + 1.5, outer: r1 - 1.5, start: 2, end: 88 },
  ]
})

function polarPoint(distance: number, angle: number): [number, number] {
  const rad = (angle * Math.PI) / 180
  return [radius.value - distance * Math.cos(rad), distance * Math.sin(rad)]
}

function arcBandPath(inner: number, outer: number, start = 0, end = 90): string {
  const [ox1, oy1] = polarPoint(outer, start)
  const [ox2, oy2] = polarPoint(outer, end)
  const [ix2, iy2] = polarPoint(inner, end)
  const [ix1, iy1] = polarPoint(inner, start)
  return `M ${ox1.toFixed(2)} ${oy1.toFixed(2)} A ${outer} ${outer} 0 0 0 ${ox2.toFixed(2)} ${oy2.toFixed(2)} L ${ix2.toFixed(2)} ${iy2.toFixed(2)} A ${inner} ${inner} 0 0 1 ${ix1.toFixed(2)} ${iy1.toFixed(2)} Z`
}

function arcLinePath(r: number, start = 0, end = 90): string {
  const [x1, y1] = polarPoint(r, start)
  const [x2, y2] = polarPoint(r, end)
  return `M ${x1.toFixed(2)} ${y1.toFixed(2)} A ${r} ${r} 0 0 0 ${x2.toFixed(2)} ${y2.toFixed(2)}`
}

const ringPaths = computed(() => {
  const { r0, r1, r2 } = ringMetrics.value
  const R = radius.value
  return {
    divider1: arcLinePath(r1),
    divider2: arcLinePath(r2),
    outerEdge: arcBandPath(r0, R - 0.5),
    outerArc: arcLinePath(R - 0.8),
  }
})

const sectors = computed(() => tools.map((tool, index) => {
  const cell = polarLayout.value[index]!
  const [x, y] = polarPoint(cell.distance, cell.angle)
  return {
    ...tool,
    row: cell.row,
    style: {
      left: `${x.toFixed(1)}px`,
      top: `${y.toFixed(1)}px`,
      '--tool-accent': tool.accent,
      '--stagger': `${cell.row * 26}ms`,
    },
  }
}))

const selectedSector = computed(() => {
  const index = tools.findIndex(tool => tool.id === active.value)
  if (index < 0) return ''
  const cell = polarLayout.value[index]!
  return arcBandPath(cell.inner, cell.outer, cell.start, cell.end)
})

// 卡片右上缺口弧线 SVG（圆心正好在卡片右上角 (cardWidth, 0)，与扇盘严格同心齐平）
const notchSeamPath = computed(() => {
  const n = notch.value
  const { cardWidth } = cardGeom.value
  const xStart = cardWidth - n
  return `M ${xStart.toFixed(2)} 0.5 A ${n} ${n} 0 0 0 ${(cardWidth - 0.5).toFixed(2)} ${n.toFixed(2)}`
})
</script>

<template>
  <div class="context-tools" data-context-tools>
    <button
      v-if="!floating"
      ref="anchor"
      class="context-anchor"
      :class="{ expanded: opened, [`tone-${usageTone}`]: usageKnown }"
      :aria-hidden="opened || undefined"
      :tabindex="opened ? -1 : 0"
      aria-label="展开快捷工具与上下文用量"
      :aria-expanded="opened"
      title="快捷工具 · 上下文用量"
      @click="toggle"
    >
      <ContextRing
        size="sm"
        :used="session.usage?.contextUsed ?? 0"
        :window="session.usage?.contextWindow ?? 0"
        :categories="session.usage?.contextCategories"
      />
    </button>

    <Teleport to="body">
      <Transition name="orbit-reveal" :duration="config.allAnimationsOff ? 0 : 280">
        <div v-if="opened" class="orbit-layer" :style="overlayStyle" data-context-tools>
          <!-- 遮罩置入同层最底 (z-index: 1)，保证永远不会遮挡 z-index: 10 的关闭锚点或卡片 -->
          <div
            class="orbit-backdrop"
            :class="{ 'with-card': Boolean(active) }"
            aria-hidden="true"
            @pointerdown="onBackdropTap"
          />

          <!-- 展开态锚点按钮：外圈保持实时分段用量环，中心显关闭叉号 -->
          <button
            v-show="!expanded"
            ref="closeAnchor"
            class="context-anchor orbit-anchor"
            :class="{ [`tone-${usageTone}`]: usageKnown }"
            aria-label="收起快捷工具带"
            aria-expanded="true"
            type="button"
            @click.stop="toggle"
          >
            <ContextRing
              size="sm"
              hide-label
              :used="session.usage?.contextUsed ?? 0"
              :window="session.usage?.contextWindow ?? 0"
              :categories="session.usage?.contextCategories"
            />
            <CoomiIcon class="close-mark" name="close" :size="14" />
          </button>

          <!-- 工具卡片区：支持「扇形联动缺口态」与「一键全屏工作区态」无缝切换 -->
          <Transition name="card-reveal" mode="out-in">
            <section
              v-if="active"
              ref="card"
              class="orbit-card"
              :class="{
                compact: !expanded && (active === 'usage' || active === 'floating'),
                expanded,
              }"
              role="dialog"
              :aria-label="title"
              aria-modal="false"
            >
              <!-- 缺口态弧形精密描边 -->
              <svg
                v-if="!expanded"
                class="notch-seam"
                :viewBox="`0 0 ${cardGeom.cardWidth} ${notch}`"
                aria-hidden="true"
              >
                <path :d="notchSeamPath" />
              </svg>

              <!-- 缺口态左上角极简标题头（去掉多余胶囊、边框徽章与碎按钮，保留清爽层次） -->
              <header v-if="!expanded" class="card-heading">
                <div class="head-identity">
                  <CoomiIcon
                    class="head-ico"
                    :style="{ color: activeTool?.accent || 'var(--blue)' }"
                    :name="activeTool?.icon || 'wrench'"
                    :size="18"
                  />
                  <h2>{{ title }}</h2>
                </div>
                <span v-if="activeMetaText" class="head-sub">{{ activeMetaText }}</span>

                <div class="head-actions">
                  <button
                    class="head-chip"
                    type="button"
                    aria-label="展开全屏工作区"
                    title="展开全屏"
                    @click="toggleExpanded"
                  >
                    <CoomiIcon name="expand" :size="13" />
                    <span>全屏</span>
                  </button>
                  <button
                    class="head-chip icon-only"
                    type="button"
                    aria-label="收起工具卡片"
                    title="收起卡片"
                    @click="closeCard"
                  >
                    <CoomiIcon name="close" :size="13" />
                  </button>
                </div>
              </header>

              <!-- 全屏态清爽实底顶栏 + 横向 8 工具速切胶囊条 -->
              <header v-else class="expanded-heading">
                <div class="exp-top">
                  <CoomiIcon
                    class="head-ico"
                    :style="{ color: activeTool?.accent || 'var(--blue)' }"
                    :name="activeTool?.icon || 'wrench'"
                    :size="18"
                  />
                  <h2>{{ title }}</h2>
                  <button
                    v-if="active !== 'usage' && usageKnown"
                    class="exp-usage"
                    :class="`tone-${usageTone}`"
                    type="button"
                    @click="showUsage"
                  >
                    {{ usagePercent }}%
                  </button>
                  <span class="exp-spacer" />
                  <button class="head-chip" type="button" aria-label="恢复扇形工具视图" @click="toggleExpanded">
                    <CoomiIcon name="minimize" :size="13" />
                    <span>扇面</span>
                  </button>
                  <button class="head-chip icon-only" type="button" aria-label="搜索会话消息" @click="triggerSearch">
                    <CoomiIcon name="search" :size="13" />
                  </button>
                  <button class="head-chip icon-only" type="button" aria-label="关闭工具面板" @click="closeOrbit">
                    <CoomiIcon name="close" :size="14" />
                  </button>
                </div>
                <nav ref="railRef" class="exp-rail" aria-label="快捷工具切换">
                  <button
                    v-for="tool in tools"
                    :key="tool.id"
                    class="rail-pill"
                    :class="{ selected: active === tool.id }"
                    :style="{ '--tool-accent': tool.accent }"
                    :aria-pressed="active === tool.id"
                    type="button"
                    @click.stop="selectRailTool(tool.id)"
                  >
                    <CoomiIcon :name="tool.icon" :size="13" />
                    <span>{{ tool.short }}</span>
                    <em v-if="tool.id === 'usage' && usageKnown" class="rail-badge">{{ usagePercent }}%</em>
                    <em v-else-if="tool.id === 'auxiliary' && auxCount" class="rail-badge" :class="{ live: auxRunning }">{{ auxCount }}</em>
                  </button>
                </nav>
              </header>

              <!-- 工具内容主视区 -->
              <div class="card-content">
                <slot v-if="active === 'usage'" name="usage" :on-search="triggerSearch" />
                <template v-else-if="active === 'version'">
                  <nav class="version-tabs" aria-label="版本管理工具">
                    <button
                      v-for="tab in versionTabs"
                      :key="tab.id"
                      :class="{ selected: version === tab.id }"
                      type="button"
                      @click="version = tab.id"
                    >
                      {{ tab.label }}
                    </button>
                  </nav>
                  <div class="version-content">
                    <component :is="versionViews[version]" embedded />
                  </div>
                </template>
                <PromptLibrary v-else-if="active === 'prompts'" embedded @fill="fill" />
                <AuxiliaryChat
                  v-else-if="active === 'auxiliary'"
                  :parent-id="session.sessionId"
                  :initial-session-id="initialChild"
                />
                <NoteLibrary v-else-if="active === 'notes'" embedded @fill="fill" />
                <MemoryView v-else-if="active === 'memory'" embedded />
                <FileManager v-else-if="active === 'files'" embedded />
                <div v-else class="floating-content">
                  <span class="floating-orb">
                    <CoomiIcon name="floatingWindow" :size="28" />
                  </span>
                  <h3>悬浮小窗聊天</h3>
                  <p>
                    {{ nativeFloating
                      ? '把当前会话收成桌面悬浮窗，切到浏览器、文档或其他 App 时也能随时查看进展与回复。'
                      : '悬浮小窗功能仅在 Android 客户端中可用。' }}
                  </p>
                  <button v-if="nativeFloating" class="floating-action" type="button" @click="openFloating">
                    <CoomiIcon name="floatingWindow" :size="15" />
                    <span>打开悬浮小窗</span>
                  </button>
                </div>
              </div>
            </section>
          </Transition>

          <!-- 一体化柔和玻璃扇形工具盘（弧形扇区高亮 + 轻柔边缘流光 + 极细同心参考弧） -->
          <Transition name="fan-fold">
            <nav v-show="!expanded" class="orbit-band" aria-label="快捷工具扇盘">
              <svg class="fan-surface" :viewBox="`0 0 ${radius} ${radius}`" aria-hidden="true">
                <path class="ring-divider" :d="ringPaths.divider1" />
                <path class="ring-divider" :d="ringPaths.divider2" />
                <path v-if="selectedSector" class="selection-sector" :d="selectedSector" />
                <path class="fan-outline" :d="ringPaths.outerEdge" pathLength="100" />
                <path class="fan-glow" :d="ringPaths.outerArc" pathLength="100" />
              </svg>

              <button
                v-for="tool in sectors"
                :key="tool.id"
                class="orbit-tool"
                :class="{
                  selected: active === tool.id,
                  core: tool.row === 0,
                  [`tone-${usageTone}`]: tool.id === 'usage' && usageKnown,
                }"
                :style="tool.style"
                :data-row="tool.row"
                :aria-label="tool.label"
                :title="tool.label"
                :aria-pressed="active === tool.id"
                type="button"
                @click.stop="choose(tool.id)"
              >
                <span class="tool-label">
                  <span class="ico-wrap">
                    <CoomiIcon :name="tool.icon" :size="16" />
                    <em v-if="tool.id === 'auxiliary' && auxCount" class="sector-badge" :class="{ live: auxRunning }">
                      {{ auxCount > 9 ? '9+' : auxCount }}
                    </em>
                    <i
                      v-else-if="tool.id === 'usage' && usageKnown && usageTone !== 'normal'"
                      class="sector-dot"
                      :class="`tone-${usageTone}`"
                      aria-hidden="true"
                    />
                    <i v-else-if="tool.id === 'files' && session.cwd" class="sector-dot" aria-hidden="true" />
                  </span>
                  <span>{{ tool.short }}</span>
                </span>
              </button>
            </nav>
          </Transition>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>

<style scoped>
.context-tools {
  display: flex;
  align-items: center;
  flex-shrink: 0;
}

/* 顶栏右上角用量圆环按钮（与左侧菜单圆形按钮对称成组） */
.context-anchor {
  position: relative;
  display: grid;
  place-items: center;
  flex-shrink: 0;
  width: 40px;
  height: 40px;
  border: 1px solid var(--border);
  border-radius: 50%;
  background: var(--fill);
  color: var(--text-2);
  transition: background .16s ease, border-color .16s ease, transform .14s ease, box-shadow .2s ease;
}
.context-anchor:active {
  background: var(--fill-press);
  transform: scale(.94);
}
.context-anchor.tone-warn {
  border-color: color-mix(in srgb, var(--warn) 42%, var(--border));
}
.context-anchor.tone-danger {
  border-color: color-mix(in srgb, var(--danger) 50%, var(--border));
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--danger) 14%, transparent);
}
.context-anchor.expanded {
  visibility: hidden;
}
.context-anchor.orbit-anchor {
  position: absolute;
  left: var(--anchor-x);
  top: var(--anchor-y);
  transform: translate(-50%, -50%);
  z-index: 10;
  background: var(--bg-elevated);
  border-color: var(--border-strong);
  box-shadow: 0 4px 16px rgba(17, 24, 39, .16);
  pointer-events: auto;
}
.context-anchor.orbit-anchor > * {
  pointer-events: none;
}
.context-anchor.orbit-anchor:active {
  transform: translate(-50%, -50%) scale(.93);
}
.context-anchor :deep(.close-mark) {
  position: absolute;
  color: var(--text-2);
  pointer-events: none;
}

/* 统一弹层上下文（遮罩 z:1 < 卡片 z:2 < 扇面 z:3 < 关闭锚点 z:10） */
.orbit-layer {
  position: fixed;
  inset: 0;
  z-index: 42;
  isolation: isolate;
  pointer-events: none;
}
.orbit-backdrop {
  position: absolute;
  inset: 0;
  z-index: 1;
  pointer-events: auto;
  background: rgba(15, 23, 42, .12);
  transition: background .22s ease, backdrop-filter .22s ease, opacity .2s ease;
}
.orbit-backdrop.with-card {
  background: rgba(15, 23, 42, .24);
  -webkit-backdrop-filter: blur(6px);
  backdrop-filter: blur(6px);
}

/* ── 一体化柔和玻璃扇形工具盘（平滑径向过渡 + 中心精准镂空） ── */
.orbit-band {
  position: absolute;
  left: calc(var(--anchor-x) - var(--orbit-radius));
  top: var(--anchor-y);
  width: var(--orbit-radius);
  height: var(--orbit-radius);
  z-index: 3;
  overflow: hidden;
  -webkit-clip-path: circle(100% at 100% 0);
  clip-path: circle(100% at 100% 0);
  -webkit-mask-image: radial-gradient(circle at 100% 0, transparent var(--core-hole), black calc(var(--core-hole) + 1px));
  mask-image: radial-gradient(circle at 100% 0, transparent var(--core-hole), black calc(var(--core-hole) + 1px));
  transform-origin: top right;
  background: radial-gradient(
    circle at 100% 0,
    color-mix(in srgb, var(--blue-soft) 50%, var(--bg-elevated)) 0%,
    color-mix(in srgb, var(--bg-elevated) 92%, var(--blue-soft)) 46%,
    color-mix(in srgb, var(--bg-elevated) 94%, var(--fill)) 100%
  );
  -webkit-backdrop-filter: blur(18px) saturate(1.16);
  backdrop-filter: blur(18px) saturate(1.16);
  filter: drop-shadow(0 10px 26px rgba(15, 23, 42, .12));
  pointer-events: none;
}
.fan-surface {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  overflow: visible;
  pointer-events: none;
}
.ring-divider {
  fill: none;
  stroke: color-mix(in srgb, var(--border-strong) 54%, transparent);
  stroke-width: .65;
}
.fan-outline {
  fill: none;
  stroke: color-mix(in srgb, var(--border-strong) 84%, transparent);
  stroke-width: .95;
}
.fan-glow {
  fill: none;
  stroke: color-mix(in srgb, var(--blue) 58%, transparent);
  stroke-width: 1.4;
  stroke-linecap: round;
  stroke-dasharray: 18 82;
  animation: orbit-edge-flow 4.2s linear infinite;
  filter: drop-shadow(0 0 2.5px color-mix(in srgb, var(--blue) 34%, transparent));
}
.selection-sector {
  fill: color-mix(in srgb, var(--active-accent, var(--blue)) 16%, var(--bg));
  stroke: color-mix(in srgb, var(--active-accent, var(--blue)) 32%, transparent);
  stroke-width: 1;
  stroke-linejoin: round;
  filter: drop-shadow(0 2px 6px color-mix(in srgb, var(--active-accent, var(--blue)) 14%, transparent));
  transition: fill .18s ease, stroke .18s ease;
}
@keyframes orbit-edge-flow { to { stroke-dashoffset: -100; } }

/* 扇面工具按键（透明底，选中由 SVG 弧形扇区 .selection-sector 高亮承托） */
.orbit-tool {
  position: absolute;
  width: 44px;
  height: 42px;
  transform: translate(-50%, -50%);
  border: 0;
  border-radius: var(--r-md);
  padding: 0;
  color: var(--text-2);
  background: transparent;
  pointer-events: auto;
  display: grid;
  place-items: center;
  transition: color .16s ease, transform .18s cubic-bezier(.22, 1, .36, 1), opacity .18s ease;
}
.orbit-tool.core {
  width: 48px;
  height: 42px;
}
.orbit-tool:active {
  transform: translate(-50%, -50%) scale(.92);
}
.orbit-tool.selected {
  background: transparent;
  box-shadow: none;
  color: var(--tool-accent, var(--blue));
  transform: translate(-50%, -50%) scale(1.04);
}
.orbit-tool.selected .tool-label > span:last-child {
  font-weight: 650;
}
.orbit-tool.tone-warn:not(.selected) { color: var(--warn); }
.orbit-tool.tone-danger:not(.selected) { color: var(--danger); }
.tool-label {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2.5px;
  pointer-events: none;
}
.tool-label > span:last-child {
  font-size: 10.5px;
  line-height: 1.15;
  white-space: nowrap;
  font-weight: 560;
}
.ico-wrap {
  position: relative;
  display: grid;
  place-items: center;
}

.sector-badge {
  position: absolute;
  top: -5px;
  right: -9px;
  min-width: 14px;
  height: 14px;
  padding: 0 3.5px;
  border-radius: var(--r-pill);
  background: var(--blue);
  color: #fff;
  font-style: normal;
  font-family: var(--font-mono);
  font-size: 9px;
  font-weight: 700;
  line-height: 14px;
  text-align: center;
}
.sector-badge.live {
  background: var(--ok);
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--ok) 25%, transparent);
}
.sector-dot {
  position: absolute;
  top: -2px;
  right: -4px;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--blue);
}
.sector-dot.tone-warn { background: var(--warn); }
.sector-dot.tone-danger { background: var(--danger); }

/* ── 联动工具卡片（右缘严格与扇形右缘 anchor-x 齐平，右上四分之一圆精准缺口） ── */
.orbit-card {
  position: absolute;
  top: var(--anchor-y);
  left: var(--card-left);
  width: var(--card-width);
  height: var(--card-height);
  z-index: 2;
  display: flex;
  flex-direction: column;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg);
  box-shadow: var(--shadow-2);
  pointer-events: auto;
  overflow: hidden;
  -webkit-mask-image: radial-gradient(circle at top right, transparent var(--notch), black calc(var(--notch) + 1px));
  mask-image: radial-gradient(circle at top right, transparent var(--notch), black calc(var(--notch) + 1px));
  transition: top .24s cubic-bezier(.22, 1, .36, 1), left .24s cubic-bezier(.22, 1, .36, 1), width .24s cubic-bezier(.22, 1, .36, 1), height .24s cubic-bezier(.22, 1, .36, 1), border-radius .24s ease;
}
.orbit-card.compact {
  height: auto;
  max-height: var(--card-height);
}
.orbit-card.expanded {
  top: calc(var(--safe-top) + 10px);
  left: 50%;
  transform: translateX(-50%);
  width: min(calc(100vw - 24px), 760px);
  height: calc(100dvh - var(--safe-top) - var(--safe-bottom) - 20px);
  max-height: none;
  border-radius: var(--r-card);
  -webkit-mask-image: none;
  mask-image: none;
}

/* 缺口弧线极细描边（与卡片 1px var(--border) 边框无痕衔接） */
.notch-seam {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: var(--notch);
  pointer-events: none;
  z-index: 4;
}
.notch-seam path {
  fill: none;
  stroke: var(--border);
  stroke-width: 1;
}

/* 缺口态左上清爽标题头 */
.card-heading {
  min-height: var(--notch);
  flex-shrink: 0;
  width: var(--heading-width);
  min-width: 0;
  padding: 16px 6px 14px 14px;
  display: flex;
  flex-direction: column;
  justify-content: flex-start;
  align-items: flex-start;
  gap: 8px;
}
.head-identity {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  min-width: 0;
}
.head-ico {
  flex-shrink: 0;
}
.head-identity h2,
.exp-top h2 {
  margin: 0;
  font-size: 16px;
  line-height: 1.3;
  font-weight: 650;
  color: var(--text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.head-sub {
  max-width: 100%;
  font-size: 12px;
  line-height: 1.35;
  color: var(--text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.head-actions {
  margin-top: auto;
  display: flex;
  align-items: center;
  flex-wrap: nowrap;
  gap: 6px;
}
.head-chip {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  height: 30px;
  padding: 0 10px;
  border: 0;
  border-radius: var(--r-sm);
  background: var(--fill);
  color: var(--text-2);
  font-size: 12px;
  font-weight: 560;
  white-space: nowrap;
  flex-shrink: 0;
  transition: background .14s ease, color .14s ease;
}
.head-chip.icon-only {
  width: 30px;
  padding: 0;
}
.head-chip:active {
  background: var(--fill-press);
  color: var(--blue);
}

/* 全屏态清爽实底顶栏 + 8 工具速切胶囊条 */
.expanded-heading {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--bg);
}
.exp-top {
  display: flex;
  align-items: center;
  gap: 8px;
}
.exp-usage {
  padding: 2px 8px;
  border-radius: var(--r-pill);
  background: var(--blue-soft);
  color: var(--blue);
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 650;
}
.exp-usage.tone-warn { background: var(--warn-soft); color: var(--warn); }
.exp-usage.tone-danger { background: var(--danger-soft); color: var(--danger); }
.exp-spacer { flex: 1; }

.exp-rail {
  display: flex;
  flex-wrap: nowrap;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
  padding-bottom: 1px;
}
.exp-rail::-webkit-scrollbar { display: none; }
.rail-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex: none;
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--border);
  border-radius: var(--r-pill);
  background: var(--bg);
  color: var(--text-2);
  font-size: 12px;
  font-weight: 560;
  white-space: nowrap;
  transition: background .14s ease, border-color .14s ease, color .14s ease;
}
.rail-pill.selected {
  border-color: color-mix(in srgb, var(--tool-accent, var(--blue)) 42%, var(--border));
  background: color-mix(in srgb, var(--tool-accent, var(--blue)) 14%, var(--bg));
  color: var(--tool-accent, var(--blue));
  font-weight: 650;
}
.rail-badge {
  font-style: normal;
  font-family: var(--font-mono);
  font-size: 10px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--fill-strong);
  color: var(--text-2);
}
.rail-badge.live {
  background: var(--ok-soft);
  color: var(--ok);
}

/* 卡片内容区 */
.card-content {
  flex: 1;
  min-height: 0;
  padding: 0 0 10px;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.card-content :deep(.prompt-library),
.card-content :deep(.transcript),
.card-content :deep(.usage-details),
.card-content :deep(.note-library),
.card-content :deep(.embedded .body),
.floating-content {
  scrollbar-gutter: stable;
  overscroll-behavior: contain;
}
.card-content :deep(.prompt-library)::-webkit-scrollbar-track,
.card-content :deep(.transcript)::-webkit-scrollbar-track,
.card-content :deep(.usage-details)::-webkit-scrollbar-track,
.card-content :deep(.note-library)::-webkit-scrollbar-track,
.card-content :deep(.embedded .body)::-webkit-scrollbar-track,
.floating-content::-webkit-scrollbar-track {
  margin: 8px 0 14px;
}
.card-content :deep(.usage-details) {
  width: 100%;
  box-sizing: border-box;
  padding: 4px 14px 8px;
  scrollbar-gutter: auto;
}
.compact .card-content {
  flex: 0 1 auto;
  max-height: calc(var(--card-height) - var(--notch));
}
.card-content :deep(.usage-title) {
  display: none;
}

/* 版本工具分段胶囊切换条 */
.version-tabs {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 4px;
  flex-shrink: 0;
  margin: 4px 14px 8px;
  padding: 3px;
  border: 1px solid var(--border);
  border-radius: var(--r-md);
  background: var(--fill);
}
.version-tabs button {
  min-width: 0;
  height: 30px;
  border-radius: var(--r-sm);
  white-space: nowrap;
  color: var(--text-3);
  background: transparent;
  font-size: 12px;
  font-weight: 600;
  transition: background .14s ease, color .14s ease, box-shadow .14s ease;
}
.version-tabs .selected {
  background: var(--bg-elevated);
  color: var(--blue);
  box-shadow: var(--shadow-1);
}
.version-content {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

/* 悬浮小窗卡片 */
.floating-content {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  margin: 4px 14px 6px;
  padding: 20px 14px;
  border-radius: var(--r-md);
  background: var(--fill);
  text-align: center;
  color: var(--text-2);
  overflow: auto;
}
.floating-orb {
  display: grid;
  place-items: center;
  width: 52px;
  height: 52px;
  border-radius: var(--r-card);
  background: var(--blue-soft);
  color: var(--blue);
}
.floating-content h3 {
  font-size: 15px;
  color: var(--text);
}
.floating-content p {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-3);
}
.floating-action {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-top: 4px;
  background: var(--blue);
  color: #fff;
  padding: 10px 18px;
  border-radius: var(--r-pill);
  font-size: 13px;
  font-weight: 600;
}
.floating-action:active { background: var(--blue-press); }

/* 动效曲线与错峰展开 */
.orbit-reveal-enter-active .orbit-backdrop,
.orbit-reveal-leave-active .orbit-backdrop {
  transition: opacity 200ms ease;
}
.orbit-reveal-enter-from .orbit-backdrop,
.orbit-reveal-leave-to .orbit-backdrop {
  opacity: 0;
}
.orbit-reveal-enter-active .orbit-band,
.orbit-reveal-leave-active .orbit-band {
  transition: transform 280ms cubic-bezier(.22, 1, .36, 1), opacity 200ms ease;
}
.orbit-reveal-enter-from .orbit-band,
.orbit-reveal-leave-to .orbit-band {
  transform: scale(.78) rotate(-8deg);
  opacity: 0;
}
.orbit-reveal-enter-active .orbit-tool {
  transition: opacity 220ms ease var(--stagger, 0ms), transform 260ms cubic-bezier(.22, 1.15, .36, 1) var(--stagger, 0ms);
}
.orbit-reveal-enter-from .orbit-tool {
  opacity: 0;
  transform: translate(-50%, -50%) scale(.72);
}

.fan-fold-enter-active, .fan-fold-leave-active {
  transition: transform 220ms cubic-bezier(.22, 1, .36, 1), opacity 180ms ease;
}
.fan-fold-enter-from, .fan-fold-leave-to {
  transform: scale(.84);
  opacity: 0;
}

.card-reveal-enter-active,
.card-reveal-leave-active,
.orbit-reveal-leave-active .orbit-card {
  transition: transform 220ms cubic-bezier(.22, 1, .36, 1), opacity 170ms ease;
  transform-origin: top right;
}
.card-reveal-enter-from,
.card-reveal-leave-to,
.orbit-reveal-leave-to .orbit-card {
  transform: translate(0, -6px) scale(.975);
  opacity: 0;
}

@media (max-width: 340px) {
  .card-heading { padding: 12px 4px 12px 12px; }
  .head-identity h2 { font-size: 14.5px; }
  .head-sub { display: none; }
}
@media (max-width: 280px) {
  .head-chip span { display: none; }
}
@media (prefers-reduced-motion: reduce) {
  .orbit-reveal-enter-active .orbit-backdrop,
  .orbit-reveal-leave-active .orbit-backdrop,
  .orbit-reveal-enter-active .orbit-band,
  .orbit-reveal-leave-active .orbit-band,
  .orbit-reveal-enter-active .orbit-tool,
  .fan-fold-enter-active,
  .fan-fold-leave-active,
  .card-reveal-enter-active,
  .card-reveal-leave-active,
  .orbit-reveal-leave-active .orbit-card,
  .orbit-card,
  .orbit-tool { transition: none; }
  .fan-glow { animation: none; stroke-dasharray: none; opacity: .55; }
}
</style>
