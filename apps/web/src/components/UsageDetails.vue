<script setup lang="ts">
/**
 * 上下文用量详情卡片（融合 CoomiPlus 104px 分段主环与官版深度统计/计费能力）：
 * - 顶部主视觉：左侧生长动画分段圆环 + 右侧核心指标（已用 / 剩余 / 消息数 / 主要占用）；
 * - 快捷操作栏：一键搜索当前会话消息 + 两步确认压缩上下文 (/compact)；
 * - 分段占比胶囊条 + 分类明细 + 性能卡片网格 + 推理强度均轮统计 + 工作目录/运行环境 + 余额计费。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import BillingDetails from './BillingDetails.vue'
import ContextRing from './ContextRing.vue'
import CoomiIcon from './CoomiIcon.vue'
import { contextSegments, formatDurationMs as formatDuration } from '@/utils/contextUsage'
import { formatCwdShort } from '@/utils/folderPicker'
import { useSessionStore } from '@/stores/session'
import { useSessionsStore } from '@/stores/sessions'

defineProps<{ runtimeInfo: unknown; envBadgeClass: string; envBadgeLabel: string; envDetail: string }>()
const emit = defineEmits<{ path: []; search: [] }>()

const session = useSessionStore()
const sessions = useSessionsStore()
const effortLabels = { auto: '自动', low: '低', medium: '中', high: '高', xhigh: '超高' } as const

const ringGrown = ref(false)
const compactArmed = ref(false)
let compactTimer: ReturnType<typeof setTimeout> | null = null

onMounted(() => {
  requestAnimationFrame(() => requestAnimationFrame(() => { ringGrown.value = true }))
})
onBeforeUnmount(() => {
  if (compactTimer) { clearTimeout(compactTimer); compactTimer = null }
})

const categories = computed(() =>
  contextSegments(session.usage?.contextUsed ?? 0, session.usage?.contextWindow ?? 0, session.usage?.contextCategories),
)
const activeBarSegments = computed(() =>
  categories.value.filter(item => item.ratio > 0.002).sort((a, b) => b.ratio - a.ratio),
)
const messageCount = computed(() =>
  session.timeline.filter(item => item.kind === 'user' || item.kind === 'assistant').length,
)
const toolCallCount = computed(() => session.timeline.filter(item => item.kind === 'tool').length)
const remainingTokens = computed(() =>
  Math.max(0, (session.usage?.contextWindow ?? 0) - (session.usage?.contextUsed ?? 0)),
)
const mainOccupancy = computed(() => {
  const used = session.usage?.contextUsed ?? 0
  const top = [...categories.value].sort((a, b) => b.share - a.share)[0]
  if (!top || top.share <= 0 || used <= 0) return '--'
  return `${top.label} ${formatTokens(Math.round(top.share * used))}`
})
const displayCwd = computed(() => formatCwdShort(session.cwd || sessions.currentCwd || '', 26))
const fullCwd = computed(() => session.cwd || sessions.currentCwd || '')
const canCompact = computed(() => !session.isBusy && messageCount.value > 0)

function formatTokens(value: number): string {
  if (value >= 1000000) return (value / 1000000).toFixed(1) + 'M'
  if (value >= 1000) return (value / 1000).toFixed(1) + 'k'
  return String(value)
}
function formatPercent(value: number | null | undefined): string {
  return value == null ? '—' : `${(value * 100).toFixed(1)}%`
}

function triggerCompact() {
  if (!canCompact.value) return
  if (!compactArmed.value) {
    compactArmed.value = true
    if (compactTimer) clearTimeout(compactTimer)
    compactTimer = setTimeout(() => { compactArmed.value = false; compactTimer = null }, 3600)
    return
  }
  compactArmed.value = false
  if (compactTimer) { clearTimeout(compactTimer); compactTimer = null }
  session.sendMessage('/compact')
}
</script>

<template>
  <div class="usage-details">
    <p class="usage-title">上下文用量</p>

    <!-- Hero 环 + 四项核心读数（参考 CoomiPlus） -->
    <div class="uc-hero">
      <ContextRing
        size="lg"
        :grown="ringGrown"
        :used="session.usage?.contextUsed ?? 0"
        :window="session.usage?.contextWindow ?? 0"
        :categories="session.usage?.contextCategories"
      />
      <div class="uc-side">
        <div class="uc-line"><span>已用窗口</span><strong>{{ session.usage ? formatTokens(session.usage.contextUsed) : '--' }}</strong></div>
        <div class="uc-line"><span>剩余空间</span><strong>{{ session.usage ? formatTokens(remainingTokens) : '--' }}</strong></div>
        <div class="uc-line"><span>会话消息</span><strong>{{ messageCount }} 条</strong></div>
        <div class="uc-line"><span>主要占用</span><strong class="uc-main-occ">{{ mainOccupancy }}</strong></div>
      </div>
    </div>

    <!-- 快捷动作条：搜索当前会话消息 + 压缩上下文 -->
    <div class="uc-actions">
      <button class="uc-act-btn" type="button" :disabled="messageCount === 0" @click="emit('search')">
        <CoomiIcon name="search" :size="14" />
        <span>搜消息</span>
        <small v-if="messageCount">{{ messageCount }}</small>
      </button>
      <button
        class="uc-act-btn"
        :class="{ armed: compactArmed }"
        type="button"
        :disabled="!canCompact"
        @click="triggerCompact"
      >
        <CoomiIcon name="compress" :size="14" />
        <span>{{ compactArmed ? '再次点击确认压缩' : '压缩上下文' }}</span>
      </button>
    </div>

    <template v-if="session.usage">
      <!-- 分段占比进度条 + 分类明细 -->
      <div class="uc-section">
        <div class="uc-sec-head">
          <span>上下文构成（估算）</span>
          <small>{{ formatTokens(session.usage.contextUsed) }} / {{ formatTokens(session.usage.contextWindow) }}</small>
        </div>
        <div class="uc-bar" aria-hidden="true">
          <i
            v-for="seg in activeBarSegments"
            :key="seg.key"
            :style="{ width: Math.max(1.5, seg.ratio * 100) + '%', background: seg.color }"
          />
        </div>
        <div class="category-grid">
          <div v-for="category in categories" :key="category.key">
            <span><i :style="{ background: category.color }" />{{ category.label }}</span>
            <strong>{{ (category.share * 100).toFixed(1) }}% · {{ formatTokens(Math.round(category.share * (session.usage.contextUsed ?? 0))) }}</strong>
          </div>
        </div>
        <p class="usage-estimate">分类为已用上下文估算占比；圆环按总窗口容量绘制，灰色轨道为剩余空间。</p>
      </div>

      <!-- 核心性能指标卡片网格 -->
      <div class="uc-metrics">
        <div class="metric-tile">
          <span>会话累计</span>
          <strong>{{ formatTokens(session.usage.total) }}</strong>
        </div>
        <div class="metric-tile">
          <span>输出速度</span>
          <strong>{{ session.usage.turnRateTps > 0 ? `${session.usage.turnRateTps.toFixed(1)} tok/s` : '--' }}</strong>
        </div>
        <div class="metric-tile">
          <span>本轮耗时</span>
          <strong>{{ session.usage.turnElapsedMs > 0 ? formatDuration(session.usage.turnElapsedMs) : '--' }}</strong>
        </div>
        <div class="metric-tile">
          <span>本轮输出</span>
          <strong>{{ formatTokens(session.usage.turnOutputTokens) }}</strong>
        </div>
        <div class="metric-tile">
          <span>工具调用</span>
          <strong>{{ toolCallCount }} 次</strong>
        </div>
        <div class="metric-tile">
          <span>缓存命中</span>
          <strong>{{ formatPercent(session.usage.turnCacheHitRate) }} / {{ formatPercent(session.usage.cacheHitRate) }}</strong>
        </div>
      </div>

      <!-- 各推理强度均轮统计 -->
      <div class="uc-section">
        <p class="uc-sec-label">各推理强度均轮统计</p>
        <div class="effort-table">
          <div class="effort-head"><span>强度</span><span>命中</span><span>耗时</span><span>用量</span></div>
          <div v-for="(label, effort) in effortLabels" :key="effort" class="effort-row">
            <span>{{ label }}</span>
            <span>{{ formatPercent(session.usage.reasoningEfforts[effort]?.cache_hit_rate) }}</span>
            <span>{{ formatDuration(session.usage.reasoningEfforts[effort]?.average_duration_ms) }}</span>
            <span>{{ session.usage.reasoningEfforts[effort]?.average_total_tokens == null ? '--' : formatTokens(session.usage.reasoningEfforts[effort]!.average_total_tokens!) }}</span>
          </div>
        </div>
      </div>
    </template>
    <p v-else class="usage-empty">发送首条消息后，这里会实时展示分段上下文占用、吞吐速度与缓存命中数据。</p>

    <!-- 工作目录与运行环境 -->
    <div class="uc-env-card">
      <div class="usage-path">
        <span class="row-k"><CoomiIcon name="folder" :size="13" />工作目录</span>
        <button class="path-btn" type="button" :title="fullCwd || '点击选择工作目录'" @click="emit('path')">
          <span>{{ displayCwd }}</span>
          <CoomiIcon name="chevronRight" :size="12" />
        </button>
      </div>
      <div v-if="runtimeInfo" class="usage-env">
        <span class="row-k"><CoomiIcon name="terminal" :size="13" />运行环境</span>
        <span class="env-row">
          <em class="env-badge" :class="envBadgeClass">{{ envBadgeLabel }}</em>
          <small v-if="envDetail" class="env-detail">{{ envDetail }}</small>
        </span>
      </div>
    </div>

    <BillingDetails />
  </div>
</template>

<style scoped>
.usage-details {
  min-height: 0;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.usage-title {
  margin: 0;
  font-size: 12px;
  font-weight: 650;
  color: var(--text-2);
}

.uc-hero {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 12px;
  border-radius: var(--r-md);
  background: var(--fill);
}
.uc-side {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.uc-line {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}
.uc-line span {
  font-size: 12px;
  color: var(--text-3);
  flex-shrink: 0;
}
.uc-line strong {
  font-family: var(--font-mono);
  font-size: 12.5px;
  font-weight: 650;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.uc-main-occ {
  font-size: 11.5px !important;
}

.uc-actions {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.uc-act-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 36px;
  padding: 0 12px;
  border: 0;
  border-radius: var(--r-sm);
  background: var(--fill);
  color: var(--text-2);
  font-size: 12.5px;
  font-weight: 560;
  transition: background .14s ease, color .14s ease;
}
.uc-act-btn:active { background: var(--fill-press); color: var(--blue); }
.uc-act-btn:disabled { opacity: .42; pointer-events: none; }
.uc-act-btn small {
  padding: 1px 6px;
  border-radius: var(--r-pill);
  background: var(--bg);
  color: var(--text-3);
  font-family: var(--font-mono);
  font-size: 10.5px;
}
.uc-act-btn.armed {
  background: var(--orange-soft);
  color: var(--orange);
}

/* 去掉多层套娃边框卡，统一用 1px 细分割线分区，保持清爽呼吸感 */
.uc-section {
  padding: 12px 0 0;
  border-top: 1px solid var(--border);
}
.uc-sec-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}
.uc-sec-head span,
.uc-sec-label {
  margin: 0 0 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-2);
}
.uc-sec-head span { margin-bottom: 0; }
.uc-sec-head small {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-3);
}
.uc-bar {
  display: flex;
  gap: 2px;
  height: 6px;
  margin-bottom: 10px;
  border-radius: var(--r-pill);
  overflow: hidden;
  background: color-mix(in srgb, var(--text) 10%, transparent);
}
.uc-bar i {
  display: block;
  height: 100%;
  border-radius: var(--r-pill);
  transition: width .4s cubic-bezier(.22, 1, .36, 1);
}

.category-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px 12px;
}
.category-grid div {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  font-size: 11.5px;
}
.category-grid span {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--text-3);
  white-space: nowrap;
}
.category-grid i {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}
.category-grid strong {
  color: var(--text-2);
  font-family: var(--font-mono);
  font-size: 11px;
  white-space: nowrap;
}
.usage-estimate {
  margin: 8px 0 0;
  font-size: 11px;
  line-height: 1.5;
  color: var(--text-3);
}

.uc-metrics {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 14px;
  padding-top: 12px;
  border-top: 1px solid var(--border);
}
.metric-tile {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.metric-tile span {
  font-size: 11px;
  color: var(--text-3);
}
.metric-tile strong {
  font-family: var(--font-mono);
  font-size: 13px;
  font-weight: 650;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.usage-empty {
  margin: 0;
  padding: 10px 12px;
  border-radius: var(--r-sm);
  background: var(--fill);
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-3);
}

.effort-table {
  display: grid;
  gap: 1px;
  font-variant-numeric: tabular-nums;
}
.effort-head, .effort-row {
  display: grid;
  grid-template-columns: 34px minmax(0, 1.3fr) minmax(0, 1fr) minmax(0, 1fr);
  align-items: center;
  gap: 6px;
  min-height: 28px;
  overflow-wrap: anywhere;
}
.effort-head { color: var(--text-3); font-size: 11px; }
.effort-row { border-top: 1px solid var(--border); color: var(--text-2); font-size: 11.5px; }
.effort-head span:not(:first-child), .effort-row span:not(:first-child) { text-align: right; }

.uc-env-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 12px;
  border-top: 1px solid var(--border);
}
.usage-path, .usage-env {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.row-k {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-3);
  flex-shrink: 0;
}
.path-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 68%;
  min-width: 0;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--blue);
  background: var(--blue-soft);
  border-radius: var(--r-sm);
  padding: 4px 9px;
}
.path-btn span {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.path-btn:active { background: var(--blue-soft-2); }
.env-row {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 3px;
  min-width: 0;
  flex: 1;
}
.env-badge {
  font-style: normal;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 9px;
  border-radius: var(--r-pill);
  white-space: nowrap;
}
.env-badge.ok { background: var(--ok-soft, #e8f5ee); color: var(--ok, #18794e); }
.env-badge.warn { background: var(--warn-soft, #fdf3e2); color: var(--warn, #b4690e); }
.env-badge.down { background: var(--fill-strong); color: var(--text-3); }
.env-detail {
  font-size: 10.5px;
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
}
</style>
