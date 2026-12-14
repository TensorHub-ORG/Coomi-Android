<script setup lang="ts">
/**
 * 主聊天窗口（箱庭舞台架构）：
 * 1) 左侧抽屉作为舞台底层常驻，打开时主会话壳 .shell 沿左轴 3D 推开并微倾
 *    （translate(var(--drawer-w)) rotateY(14deg) + 左侧圆角裁切 + 柔光阴影），
 *    横屏/降级模式自动切 2D 平移，平板宽屏（>=768px）常驻分栏；
 * 2) 跟随滚动交给 useAutoScroll，仅响应真实用户手势脱离，进入/切换会话稳定置底；
 * 3) 右缘左滑打开产物思维导图，与左侧抽屉手势互斥。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { DynamicScroller, DynamicScrollerItem } from 'vue-virtual-scroller'
import 'vue-virtual-scroller/dist/vue-virtual-scroller.css'
import { useSessionStore } from '@/stores/session'
import { useSessionsStore } from '@/stores/sessions'
import { useConfigStore } from '@/stores/config'
import { apiGet } from '@/bridge/http'
import { DEMO_PROMPT, isUnattended, shouldAutoplay } from '@/bridge/demoMode'
import { useAutoScroll } from '@/composables/useAutoScroll'
import { buildTimelineBlocks, type TimelineBlockItem } from '@/utils/chatTimeline'
import type { ApprovalDecision } from '@/protocol/commands'
import TopBar from '@/components/TopBar.vue'
import SideDrawer from '@/components/SideDrawer.vue'
import ArtifactMindMap from '@/components/ArtifactMindMap.vue'
import StatusBar from '@/components/StatusBar.vue'
import Composer from '@/components/Composer.vue'
import EmptyState from '@/components/EmptyState.vue'
import TimelineBlock from '@/components/TimelineBlock.vue'
import LoopProgressBar from '@/components/LoopProgressBar.vue'
import ApprovalSheet from '@/components/ApprovalSheet.vue'
import QuestionSheet from '@/components/QuestionSheet.vue'
import HistorySearch, { type SearchItem } from '@/components/HistorySearch.vue'
import CoomiIcon from '@/components/CoomiIcon.vue'
import { registerOverlay, unregisterOverlay } from '@/bridge/overlayStack'
import { chatScroll } from '@/stores/viewState'

const composerModesOpen = ref(false)
const session = useSessionStore()
const sessions = useSessionsStore()
const config = useConfigStore()

const scroller = ref<HTMLElement | null>(null)
const virtualScroller = ref<InstanceType<typeof DynamicScroller> | null>(null)
const content = ref<HTMLElement | null>(null)

// ── 箱庭舞台：抽屉 3D 推开 + 手势跟手 + 平板分栏 ──────────────────────
const drawerOpen = ref(false)
const drawerLive = ref(false)
const drawerDragging = ref(false)
const dragProgress = ref(0)
let drawerLiveTimer: ReturnType<typeof setTimeout> | null = null

const viewportW = ref(typeof window !== 'undefined' ? window.innerWidth : 390)
const viewportH = ref(typeof window !== 'undefined' ? window.innerHeight : 844)
const prefersReducedMotion = ref(
  typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches,
)

const isTablet = computed(() => viewportW.value >= 768 && viewportW.value > viewportH.value)
const fxLite = computed(
  () =>
    config.allAnimationsOff
    || prefersReducedMotion.value
    || (!isTablet.value && viewportW.value > viewportH.value),
)
const drawerWidthPx = computed(() =>
  isTablet.value ? 280 : Math.min(Math.round(viewportW.value * 0.82), 320),
)

function syncViewport() {
  viewportW.value = window.innerWidth
  viewportH.value = window.innerHeight
  if (isTablet.value && drawerOpen.value) closeDrawer()
}

function markDrawerLive(open: boolean) {
  if (drawerLiveTimer) { clearTimeout(drawerLiveTimer); drawerLiveTimer = null }
  if (open) {
    drawerLive.value = true
  } else {
    drawerLiveTimer = setTimeout(() => {
      drawerLiveTimer = null
      if (!drawerOpen.value && !drawerDragging.value) drawerLive.value = false
    }, 360)
  }
}

function openDrawer() {
  if (isTablet.value) return
  drawerOpen.value = true
  dragProgress.value = 1
  markDrawerLive(true)
  registerOverlay('side-drawer', closeDrawer)
  window.dispatchEvent(new CustomEvent('coomi:drawer-state', { detail: { open: true } }))
}
function closeDrawer() {
  drawerOpen.value = false
  dragProgress.value = 0
  markDrawerLive(false)
  unregisterOverlay('side-drawer')
  window.dispatchEvent(new CustomEvent('coomi:drawer-state', { detail: { open: false } }))
}
function toggleDrawer() {
  if (isTablet.value) return
  if (drawerOpen.value) closeDrawer()
  else openDrawer()
}

// 抽屉交互跟手拖拽状态
let edgeTouchActive = false
let edgeStartX = 0
let edgeStartY = 0
let edgeBaseProgress = 0
let edgeLocked: 'none' | 'drawer' | 'ignore' = 'none'

function onStageTouchStart(e: TouchEvent) {
  if (isTablet.value || e.touches.length !== 1 || mindMapOpen.value) return
  const x = e.touches[0].clientX
  const y = e.touches[0].clientY
  if (!drawerOpen.value && x <= 28) {
    edgeTouchActive = true
    edgeStartX = x
    edgeStartY = y
    edgeBaseProgress = 0
    edgeLocked = 'none'
  } else if (drawerOpen.value && x >= drawerWidthPx.value - 24) {
    edgeTouchActive = true
    edgeStartX = x
    edgeStartY = y
    edgeBaseProgress = 1
    edgeLocked = 'none'
  } else {
    edgeTouchActive = false
  }
}

function onStageTouchMove(e: TouchEvent) {
  if (!edgeTouchActive || e.touches.length !== 1) return
  const dx = e.touches[0].clientX - edgeStartX
  const dy = e.touches[0].clientY - edgeStartY
  if (edgeLocked === 'none') {
    if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return
    if (Math.abs(dx) > Math.abs(dy) * 1.2) {
      edgeLocked = 'drawer'
      drawerDragging.value = true
      drawerLive.value = true
    } else {
      edgeLocked = 'ignore'
      edgeTouchActive = false
      return
    }
  }
  if (edgeLocked === 'drawer') {
    const p = edgeBaseProgress + dx / Math.max(drawerWidthPx.value, 1)
    dragProgress.value = Math.max(0, Math.min(1, p))
  }
}

function onStageTouchEnd() {
  if (!edgeTouchActive) return
  const wasDragging = edgeLocked === 'drawer'
  edgeTouchActive = false
  edgeLocked = 'none'
  if (!wasDragging) return
  drawerDragging.value = false
  const threshold = edgeBaseProgress === 0 ? 0.28 : 0.72
  if (dragProgress.value >= threshold) openDrawer()
  else closeDrawer()
}

const stageStyle = computed(() => {
  const vars: Record<string, string> = {
    '--drawer-w': `${drawerWidthPx.value}px`,
  }
  if (drawerDragging.value) {
    vars['--drag-p'] = dragProgress.value.toFixed(4)
  }
  return vars
})

/** 产物思维导图抽屉：从右边缘左滑打开，与左侧会话抽屉互斥。 */
const mindMapOpen = ref(false)
let mindMapTouchStartX = 0
let mindMapTouchStartY = 0
let mindMapTouching = false
let runningPoll: ReturnType<typeof setInterval> | null = null

function settleVirtualBottom() {
  const el = scroller.value
  if (!el) return
  el.scrollTop = el.scrollHeight
}

const { following, follow, jumpToBottom } = useAutoScroll(scroller, settleVirtualBottom)
const savedScroll = chatScroll.get(session.sessionId)
if (savedScroll) following.value = savedScroll.following

const positioning = ref(false)
let positionRevision = 0
let settleTimer: ReturnType<typeof setTimeout> | null = null

async function positionAtBottom(revision: number) {
  await nextTick()
  await new Promise<void>(resolve => requestAnimationFrame(() => resolve()))
  if (revision !== positionRevision) return
  jumpToBottom()
  await new Promise<void>(resolve => requestAnimationFrame(() => resolve()))
  if (revision !== positionRevision) return
  jumpToBottom()
  positioning.value = false
  // 虚拟滚动器完成异步行高测量后再静默补齐一次，确保进入长会话一定贴底。
  if (settleTimer) clearTimeout(settleTimer)
  settleTimer = setTimeout(() => {
    settleTimer = null
    if (revision === positionRevision && following.value) jumpToBottom()
  }, 120)
}

watch([() => session.sessionId, () => session.viewRevision, () => session.restoring], async () => {
  const revision = ++positionRevision
  positioning.value = true
  if (session.restoring) return
  await positionAtBottom(revision)
}, { flush: 'sync' })

const blocks = computed<TimelineBlockItem[]>(() => buildTimelineBlocks(session.timeline, session.isBusy))

/** 长会话渲染窗口化：默认只把最近 120 块交给虚拟列表，顶部按需加载更早记录，避免超长对话 O(n) 卡顿。 */
const WINDOW_BLOCKS = 120
const extraWindows = ref(0)
watch(() => session.sessionId, () => { extraWindows.value = 0 })

const windowLimit = computed(() => WINDOW_BLOCKS * (extraWindows.value + 1))
const hiddenBlocks = computed(() => Math.max(0, blocks.value.length - windowLimit.value))
const visibleBlocks = computed<TimelineBlockItem[]>(() => {
  const all = blocks.value
  return all.length <= windowLimit.value ? all : all.slice(all.length - windowLimit.value)
})

function loadEarlierBlocks() {
  const el = scroller.value
  const prevHeight = el?.scrollHeight ?? 0
  const prevTop = el?.scrollTop ?? 0
  extraWindows.value += 1
  void nextTick(() => {
    if (!el) return
    const delta = el.scrollHeight - prevHeight
    if (delta > 0) el.scrollTop = prevTop + delta
  })
}

function syncDigitalLifeMode() {
  config.syncDigitalLifeEnabled()
  if (!session.isBusy) session.syncLifeMode()
}

let ro: ResizeObserver | null = null

let healthRetryTimer: ReturnType<typeof setTimeout> | null = null
let chatAlive = true

async function loadRuntimeHealth(attempt = 0): Promise<void> {
  if (!chatAlive) return
  try {
    const h = await apiGet<{ cwd?: string }>('/api/runtime/health')
    if (h?.cwd) {
      sessions.setCurrentCwd(h.cwd)
      return
    }
    throw new Error('health missing cwd')
  } catch {
    if (chatAlive && attempt < 6) {
      healthRetryTimer = setTimeout(() => { void loadRuntimeHealth(attempt + 1) }, 900)
    }
  }
}

onMounted(() => {
  syncViewport()
  window.addEventListener('resize', syncViewport)
  session.connect()
  window.addEventListener('coomi:flush-persistence', session.flushPersistence)
  void loadRuntimeHealth()
  void sessions.syncFromEngine()
  if (config.providers.length === 0) void config.fetchProviders()
  void config.syncGlobalMemoryFromEngine()
  syncDigitalLifeMode()
  window.addEventListener('focus', syncDigitalLifeMode)
  document.addEventListener('visibilitychange', session.resumeFromBackground)
  void sessions.refreshRunning()
  runningPoll = setInterval(() => {
    sessions.refreshRunning()
    void session.refreshLifeUnread()
    session.autoDeliverLifeIfReady()
  }, 2000)
  void session.refreshLifeUnread()
  if (typeof ResizeObserver !== 'undefined') {
    ro = new ResizeObserver(() => follow())
    if (content.value) ro.observe(content.value)
    if (scroller.value) ro.observe(scroller.value)
  }
  nextTick(() => {
    if (savedScroll && !savedScroll.following && scroller.value) {
      scroller.value.scrollTop = savedScroll.top
    } else {
      const revision = ++positionRevision
      void positionAtBottom(revision)
    }
  })
  if (shouldAutoplay() && session.timeline.length === 0) {
    setTimeout(() => { if (session.timeline.length === 0) session.sendMessage(DEMO_PROMPT) }, 700)
  }
  window.addEventListener('touchstart', onMindMapTouchStart, { passive: true })
  window.addEventListener('touchmove', onMindMapTouchMove, { passive: true })
  window.addEventListener('touchend', onMindMapTouchEnd)
})

onBeforeUnmount(() => {
  chatAlive = false
  if (healthRetryTimer) { clearTimeout(healthRetryTimer); healthRetryTimer = null }
  window.removeEventListener('resize', syncViewport)
  if (drawerLiveTimer) { clearTimeout(drawerLiveTimer); drawerLiveTimer = null }
  if (settleTimer) { clearTimeout(settleTimer); settleTimer = null }
  if (scroller.value) chatScroll.set(session.sessionId, { top: scroller.value.scrollTop, following: following.value })
  unregisterOverlay('side-drawer')
  unregisterOverlay('artifact-mindmap')
  window.removeEventListener('coomi:flush-persistence', session.flushPersistence)
  window.removeEventListener('focus', syncDigitalLifeMode)
  document.removeEventListener('visibilitychange', session.resumeFromBackground)
  positionRevision += 1
  session.flushPersistence()
  window.removeEventListener('touchstart', onMindMapTouchStart)
  window.removeEventListener('touchmove', onMindMapTouchMove)
  window.removeEventListener('touchend', onMindMapTouchEnd)
  if (runningPoll) { clearInterval(runningPoll); runningPoll = null }
  ro?.disconnect(); ro = null
})

if (isUnattended()) {
  const AUTOPILOT_DELAY = 1600
  watch(() => session.pendingApproval?.callId, id => {
    if (!id) return
    setTimeout(() => { if (session.pendingApproval?.callId === id) session.approve(id, 'allow') }, AUTOPILOT_DELAY)
  })
  watch(() => session.pendingQuestion?.callId, id => {
    if (!id) return
    setTimeout(() => {
      const q = session.pendingQuestion
      if (q?.callId === id) {
        session.answerQuestion(id, Object.fromEntries(q.questions.map(question => [question.id, question.options[0]?.label ?? ''])))
      }
    }, AUTOPILOT_DELAY)
  })
}

watch(() => session.timeline.length, () => nextTick(follow))
watch(() => session.usage?.output, () => follow(), { deep: false })
watch(() => session.usage?.turnOutputTokens, () => follow(), { deep: false })
watch([() => config.digitalLifeEnabled, () => config.lifeGlobalMode, () => session.isBusy], ([, , busy]) => {
  if (!busy) session.syncLifeMode()
})

function onDecide(callId: string, decision: ApprovalDecision) { session.approve(callId, decision) }
function onAnswer(callId: string, answers: Record<string, string>) { session.answerQuestion(callId, answers) }
function openMindMap() { mindMapOpen.value = true; registerOverlay('artifact-mindmap', closeMindMap) }
function closeMindMap() { mindMapOpen.value = false; unregisterOverlay('artifact-mindmap') }

// ── 会话历史消息关键词搜索（从顶栏用量卡/扇形工具头触发） ──
const searchOpen = ref(false)
const searchItems = computed<SearchItem[]>(() => {
  const out: SearchItem[] = []
  blocks.value.forEach((block, index) => {
    if (block.t === 'one' && (block.item.kind === 'user' || block.item.kind === 'assistant')) {
      const text = block.item.content.trim()
      if (text) out.push({ blockIndex: index, messageId: block.item.id, kind: block.item.kind, text })
    }
  })
  return out
})

function onSearchJump(blockIndex: number) {
  searchOpen.value = false
  following.value = false
  const total = blocks.value.length
  const needed = total - blockIndex
  if (needed > windowLimit.value) {
    extraWindows.value = Math.max(extraWindows.value, Math.ceil(needed / WINDOW_BLOCKS) - 1)
  }
  void nextTick(() => {
    const startIdx = Math.max(0, blocks.value.length - windowLimit.value)
    const visibleIdx = Math.max(0, blockIndex - startIdx)
    const list = virtualScroller.value as unknown as { scrollToItem?: (idx: number) => void } | null
    list?.scrollToItem?.(visibleIdx)
    requestAnimationFrame(() => {
      const host = scroller.value
      const target = host?.querySelector<HTMLElement>(`[data-index="${visibleIdx}"]`)
      if (host && target) {
        const tRect = target.getBoundingClientRect()
        const hRect = host.getBoundingClientRect()
        host.scrollTop += tRect.top - hRect.top - Math.max(24, (host.clientHeight - tRect.height) / 3)
      }
    })
  })
}

/** 从右边缘左滑打开产物思维导图 */
function onMindMapTouchStart(e: TouchEvent) {
  if (e.touches.length !== 1 || mindMapOpen.value || drawerOpen.value) return
  mindMapTouchStartX = e.touches[0].clientX
  mindMapTouchStartY = e.touches[0].clientY
  mindMapTouching = true
}
function onMindMapTouchMove(e: TouchEvent) {
  if (!mindMapTouching) return
  const dx = e.touches[0].clientX - mindMapTouchStartX
  const dy = e.touches[0].clientY - mindMapTouchStartY
  if (Math.abs(dx) < Math.abs(dy)) return
  if (dx < -60 && mindMapTouchStartX > window.innerWidth - 40) {
    openMindMap()
    mindMapTouching = false
  }
}
function onMindMapTouchEnd() { mindMapTouching = false }

watch(() => session.pendingApproval?.callId, (id, previous) => {
  if (previous) unregisterOverlay(`approval:${previous}`)
  if (id) registerOverlay(`approval:${id}`, () => session.approve(id, 'deny'))
})
watch(() => session.pendingQuestion?.callId, (id, previous) => {
  if (previous) unregisterOverlay(`question:${previous}`)
  if (id) registerOverlay(`question:${id}`, () => session.answerQuestion(id, {}))
})
</script>

<template>
  <div
    class="chat"
    :class="{
      'minimal-ui': config.minimalUi,
      'drawer-open': drawerOpen && !isTablet,
      'drawer-live': drawerLive && !isTablet,
      'drawer-dragging': drawerDragging && !isTablet,
      'fx-lite': fxLite,
      tablet: isTablet,
    }"
    :style="stageStyle"
    @touchstart.passive="onStageTouchStart"
    @touchmove.passive="onStageTouchMove"
    @touchend="onStageTouchEnd"
    @touchcancel="onStageTouchEnd"
  >
    <SideDrawer :open="drawerOpen || isTablet" :tablet="isTablet" @close="closeDrawer" />

    <div class="shell-shade" aria-hidden="true" />
    <div class="shell">
      <div class="shell-lid">
      <TopBar :menu-open="drawerOpen || isTablet" @menu="toggleDrawer" @search="searchOpen = true" />

      <main ref="scroller" class="stream" :style="{ visibility: session.restoring || positioning ? 'hidden' : 'visible' }" :aria-busy="session.restoring">
        <div v-if="session.timeline.length === 0" ref="content" class="inner empty-inner">
          <EmptyState v-if="session.timeline.length === 0" />
        </div>
        <template v-else>
          <div v-if="hiddenBlocks > 0" class="earlier-wrap">
            <button class="earlier-btn" type="button" @click="loadEarlierBlocks">
              加载更早的 {{ Math.min(hiddenBlocks, WINDOW_BLOCKS) }} 条记录（剩余 {{ hiddenBlocks }} 条）
            </button>
          </div>
          <DynamicScroller
            :key="`${session.sessionId}:${session.viewRevision}`"
            ref="virtualScroller"
            :items="visibleBlocks"
            key-field="key"
            :min-item-size="48"
            :buffer="640"
            class="virtual-stream"
            page-mode
          >
            <template #default="{ item, index, active }">
              <DynamicScrollerItem
                :item="item"
                :active="active"
                :size-dependencies="item.t === 'one' ? [item.item] : item.t === 'tools' ? [item.cards] : [item.blocks, item.running]"
                :data-index="index"
                class="virtual-item"
              >
                <TimelineBlock :block="item" />
              </DynamicScrollerItem>
            </template>
          </DynamicScroller>
        </template>
      </main>

      <Transition name="pop">
        <button v-if="!following && !composerModesOpen" class="to-bottom" aria-label="回到底部" @click="jumpToBottom">
          <CoomiIcon name="arrowDown" :size="18" />
        </button>
      </Transition>

      <LoopProgressBar v-if="(session.plan.active && session.plan.steps.length) || session.loop.active" />
      <div v-if="session.retryConfirmation" class="retry-confirm">
        <div><CoomiIcon name="alert" :size="16" /><span>{{ session.retryConfirmation }}</span></div>
        <div class="retry-actions">
          <button class="retry-secondary" @click="session.dismissRetry()">结束任务</button>
          <button class="retry-primary" @click="session.retryInterruptedTurn()">继续重试</button>
        </div>
      </div>
      <div v-if="session.undoConfirm" class="retry-confirm">
        <div><CoomiIcon name="arrowLeft" :size="16" /><span>回撤这一轮</span></div>
        <p v-if="session.undoConfirm.busy">正在核对或恢复，请稍候…</p>
        <p v-if="session.undoConfirm.error" role="alert">{{ session.undoConfirm.error }}</p>
        <template v-if="session.undoConfirm.preview">
          <p>仅撤回对话会保留已执行的修改。恢复文件只处理下列本轮记录的修改，Git 提交和暂存区保持不变。</p>
          <ul v-if="session.undoConfirm.preview.files.length" class="undo-files">
            <li v-for="file in session.undoConfirm.preview.files" :key="file.path">{{ file.action === 'delete' ? '移除新增文件' : '恢复原内容' }}：{{ file.path }}</li>
          </ul>
          <p v-else>没有可恢复的文件修改。</p>
          <p v-for="warning in session.undoConfirm.preview.warnings" :key="warning">{{ warning }}</p>
          <p v-for="conflict in session.undoConfirm.preview.conflicts" :key="conflict" role="alert">{{ conflict }}</p>
          <p v-if="session.undoConfirm.preview.conflicts.length">文件恢复已阻止；后续修改会保留。仍可选择仅撤回对话。</p>
        </template>
        <div class="retry-actions">
          <button class="retry-secondary" :disabled="session.undoConfirm.busy" @click="session.cancelUndo()">取消</button>
          <button v-if="session.undoConfirm.error || session.undoConfirm.preview?.conflicts.length" class="retry-secondary" :disabled="session.undoConfirm.busy" @click="session.requestUndo(session.undoConfirm.mid)">重新预览</button>
          <button class="retry-secondary" :disabled="session.undoConfirm.busy || !session.undoConfirm.preview" @click="session.confirmUndo(false)">仅撤回对话</button>
          <button v-if="session.undoConfirm.preview?.files.length" class="retry-primary" :disabled="session.undoConfirm.busy || !!session.undoConfirm.preview?.conflicts.length" @click="session.confirmUndo(true)">恢复文件并撤回</button>
        </div>
      </div>
      <Transition name="pop">
        <button
          v-if="session.lifeUnread.length && session.isGlobalSession && session.mode === 'life' && !session.isBusy"
          class="life-pill"
          type="button"
          @click="session.deliverLife()"
        >
          <CoomiIcon name="lifeRings" :size="15" />
          <span class="life-pill-label">{{ session.lifeUnreadName || '数字生命体' }} 想对你说</span>
          <span class="life-pill-preview">{{ session.lifeUnread[0].text }}</span>
        </button>
      </Transition>
      <StatusBar v-if="!composerModesOpen" />
      <Composer @modes-open="composerModesOpen = $event" />
      </div>
    </div>

    <div class="drawer-veil" aria-hidden="true" />
    <div v-if="drawerOpen && !isTablet" class="drawer-tap" aria-label="收起侧边栏" @click="closeDrawer" />

    <ArtifactMindMap :open="mindMapOpen" @close="closeMindMap" />
    <HistorySearch v-if="searchOpen" :items="searchItems" @close="searchOpen = false" @jump="onSearchJump" />

    <ApprovalSheet
      v-if="session.pendingApproval"
      :card="session.pendingApproval"
      @decide="(d: ApprovalDecision) => onDecide(session.pendingApproval!.callId, d)"
    />
    <QuestionSheet
      v-else-if="session.pendingQuestion"
      :card="session.pendingQuestion"
      @answer="(answers: Record<string, string>) => onAnswer(session.pendingQuestion!.callId, answers)"
    />
  </div>
</template>

<style scoped>
.chat {
  position: relative;
  height: 100%;
  min-height: 0;
  background-color: var(--bg);
  background-image:
    linear-gradient(var(--chat-background-overlay), var(--chat-background-overlay)),
    var(--chat-background-image);
  background-position: center;
  background-size: cover;
  overflow: hidden;
  perspective: 1100px;
}
.chat.drawer-open,
.chat.drawer-live {
  background-color: var(--page);
  background-image: none;
}
.chat.tablet {
  display: flex;
  perspective: none;
  background-color: var(--page);
  background-image: none;
}

/* ── 箱庭主会话舞台壳 ── */
.shell {
  position: relative;
  z-index: 10;
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background-color: var(--bg);
  background-image:
    linear-gradient(var(--chat-background-overlay), var(--chat-background-overlay)),
    var(--chat-background-image);
  background-position: center;
  background-size: cover;
  transform-origin: left center;
  backface-visibility: hidden;
  transition: transform .34s cubic-bezier(.22, .68, .19, 1);
  will-change: transform;
}
.chat.drawer-open > .shell {
  transform: translateX(var(--drawer-w)) rotateY(14deg);
}
.chat.drawer-open > .shell,
.chat.drawer-live > .shell {
  clip-path: inset(0 round 34px 0 0 34px);
}
.chat.fx-lite.drawer-open > .shell {
  transform: translateX(var(--drawer-w));
}
.chat.drawer-dragging > .shell {
  transition: none;
  transform: translateX(calc(var(--drawer-w) * var(--drag-p, 0))) rotateY(calc(14deg * var(--drag-p, 0)));
}
.chat.fx-lite.drawer-dragging > .shell {
  transform: translateX(calc(var(--drawer-w) * var(--drag-p, 0)));
}
.chat.tablet > .shell {
  transform: none !important;
  clip-path: none !important;
}
/* 内容模糊只作用在内层 .shell-lid（参考 CoomiPlus），保证 .shell 的 34px 圆角裁切边缘锐利无白溢 */
.shell-lid {
  position: relative;
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  transition: filter .14s linear;
}
.chat.drawer-open:not(.fx-lite):not(.tablet) > .shell > .shell-lid {
  filter: blur(4px);
}

/* ── 立体舞台阴影层与玻璃光泽遮罩 ── */
.shell-shade {
  position: absolute;
  inset: 0;
  z-index: 9;
  border-radius: 34px 0 0 34px;
  pointer-events: none;
  opacity: 0;
  transform-origin: left center;
  box-shadow: -6px 0 28px rgba(17, 22, 31, .16), -2px 0 10px rgba(17, 22, 31, .1);
  transition: opacity .34s cubic-bezier(.22, .68, .19, 1), transform .34s cubic-bezier(.22, .68, .19, 1);
}
.chat.drawer-open > .shell-shade {
  opacity: 1;
  transform: translateX(var(--drawer-w)) rotateY(14deg);
}
.chat.fx-lite.drawer-open > .shell-shade {
  transform: translateX(var(--drawer-w));
}
.chat.drawer-dragging > .shell-shade {
  transition: none;
  opacity: var(--drag-p, 0);
  transform: translateX(calc(var(--drawer-w) * var(--drag-p, 0))) rotateY(calc(14deg * var(--drag-p, 0)));
}
.chat.tablet > .shell-shade { display: none; }

.drawer-veil {
  position: absolute;
  inset: 0;
  z-index: 11;
  border-radius: 34px 0 0 34px;
  overflow: hidden;
  pointer-events: none;
  opacity: 0;
  transform-origin: left center;
  background: rgba(10, 12, 16, .16);
  transition: opacity .34s cubic-bezier(.22, .68, .19, 1), transform .34s cubic-bezier(.22, .68, .19, 1);
  will-change: transform;
}
.chat.drawer-open > .drawer-veil {
  opacity: 1;
  transform: translateX(var(--drawer-w)) rotateY(14deg);
}
.chat.fx-lite.drawer-open > .drawer-veil {
  transform: translateX(var(--drawer-w));
}
.chat.drawer-dragging > .drawer-veil {
  transition: none;
  opacity: var(--drag-p, 0);
  transform: translateX(calc(var(--drawer-w) * var(--drag-p, 0))) rotateY(calc(14deg * var(--drag-p, 0)));
}
.chat.tablet > .drawer-veil { display: none; }
:root[data-theme='dark'] .drawer-veil { background: rgba(0, 0, 0, .42); }

.drawer-tap {
  position: absolute;
  top: 0;
  bottom: 0;
  left: var(--drawer-w);
  right: 0;
  z-index: 12;
  background: transparent;
}

.stream {
  flex: 1; min-width: 0; min-height: 0; max-width: 100%; overflow-x: hidden; overflow-y: auto;
  -webkit-overflow-scrolling: touch; overscroll-behavior-y: contain;
}
.inner {
  display: flex; flex-direction: column; gap: 12px;
  width: 100%; min-width: 0; min-height: 100%; padding: 10px 12px 18px; overflow-x: hidden;
}
.empty-inner { min-height: 100%; }
.virtual-stream { width: 100%; min-width: 0; padding: 10px 12px 18px; overflow: visible; }
.virtual-item { width: 100%; min-width: 0; padding-bottom: 12px; }
.earlier-wrap { display: flex; justify-content: center; padding: 10px 12px 0; }
.earlier-btn {
  padding: 7px 14px; border: 1px solid var(--border); border-radius: var(--r-pill);
  background: var(--fill); color: var(--text-2); font-size: 12px;
}
.earlier-btn:active { background: var(--fill-press); }

.to-bottom {
  position: absolute; left: 50%; bottom: 142px; z-index: 8;
  display: grid; place-items: center;
  width: 38px; height: 38px; margin-left: -19px;
  border: 1px solid var(--border); border-radius: 50%;
  background: var(--bg); color: var(--text-2);
  box-shadow: var(--shadow-2);
}
.to-bottom:active { background: var(--fill); }
.pop-enter-active, .pop-leave-active { transition: opacity .18s ease, transform .18s ease; }
.pop-enter-from, .pop-leave-to { opacity: 0; transform: translateY(8px) scale(.9); }

.life-pill {
  display: flex; align-items: center; gap: 7px;
  margin: 0 12px 6px; padding: 8px 12px;
  border: 1px solid color-mix(in srgb, var(--accent) 45%, var(--border));
  border-radius: 12px;
  background: linear-gradient(105deg, color-mix(in srgb, var(--accent-soft) 80%, var(--bg)), var(--bg));
  color: var(--accent);
  box-shadow: var(--shadow-1);
  text-align: left;
}
.life-pill-label { flex: none; font-size: 12.5px; font-weight: 650; }
.life-pill-preview {
  flex: 1; min-width: 0; overflow: hidden; white-space: nowrap; text-overflow: ellipsis;
  color: var(--text-3); font-size: 12px;
}

.retry-confirm { margin: 0 12px 6px; padding: 10px 12px; border: 1px solid var(--border); border-radius: 8px; background: var(--bg); box-shadow: var(--shadow-1); max-height: 45vh; overflow-y: auto; }
.retry-confirm > div:first-child { display: flex; align-items: center; gap: 7px; font-size: 13px; color: var(--text-2); }
.undo-files { max-height: 160px; overflow-y: auto; padding-left: 18px; font-size: 12px; overflow-wrap: anywhere; }
.retry-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 9px; }
.retry-actions button { min-height: 34px; padding: 0 13px; border-radius: 6px; font-size: 13px; font-weight: 600; }
.retry-secondary { background: var(--fill); color: var(--text-2); }
.retry-primary { background: var(--blue); color: #fff; }
</style>
