<script setup lang="ts">
/**
 * 上下文用量圆环（多段彩色圆角进度环 + 语义告警）：
 * - sm：顶栏右上角锚点纯图形小环（24px SVG，置于 40px 圆形按钮内），不显示中心数字或 “—”，
 *   空态仅呈现安静的细灰圆环，有用量时平滑绘制多段圆角彩色进度弧；
 * - lg：用量详情卡片内 100px 主环，带柔和内盘、清晰中心百分比读数与展开生长动效。
 * - 当后端尚未细分 contextCategories 时，按用量比例绘制单段语义色圆弧（正常蓝 / >=75% 琥珀 / >=90% 警示红）。
 */
import { computed } from 'vue'
import { contextSegments, nonnegative } from '@/utils/contextUsage'

const props = withDefaults(defineProps<{
  used: number
  window: number
  categories?: Partial<Record<string, number>>
  size?: 'sm' | 'lg'
  grown?: boolean
  hideLabel?: boolean
}>(), {
  size: 'sm',
  grown: true,
  hideLabel: false,
})

const hasWindow = computed(() => nonnegative(props.window) > 0)
const percent = computed(() => {
  if (!hasWindow.value) return null
  return Math.min(100, Math.max(0, Math.round((nonnegative(props.used) / nonnegative(props.window)) * 100)))
})

const tone = computed<'normal' | 'warn' | 'danger'>(() => {
  const p = percent.value ?? 0
  if (p >= 90) return 'danger'
  if (p >= 75) return 'warn'
  return 'normal'
})

interface DrawnSegment {
  key: string
  color: string
  dash: string
  offset: number
}

const segments = computed<DrawnSegment[]>(() => {
  const raw = contextSegments(props.used, props.window, props.categories)
    .filter(seg => seg.ratio > 0.002)
    .sort((a, b) => b.ratio - a.ratio)

  if (!raw.length) return []

  const hasExplicitCategories = Object.values(props.categories ?? {}).some(v => nonnegative(v) > 0)
  const singleSemanticColor = tone.value === 'danger'
    ? 'var(--danger)'
    : tone.value === 'warn'
      ? 'var(--warn)'
      : 'var(--blue)'

  const gap = raw.length > 1 ? (props.size === 'lg' ? 2.6 : 3.2) : 0
  let cursor = 0

  return raw.map(seg => {
    const pct = seg.ratio * 100
    const visibleLen = Math.max(0.9, pct - gap)
    const offset = -cursor
    cursor += pct
    const color = (!hasExplicitCategories && raw.length === 1) ? singleSemanticColor : seg.color
    return {
      key: seg.key,
      color,
      dash: props.grown ? `${visibleLen.toFixed(2)} ${(100 - visibleLen).toFixed(2)}` : '0 100',
      offset,
    }
  })
})
</script>

<template>
  <span
    class="context-ring"
    :class="[`size-${size}`, `tone-${tone}`, { grown }]"
    role="img"
    :aria-label="percent === null ? '上下文窗口未知' : `上下文使用 ${percent}%，分类为估算`"
  >
    <svg class="ring-svg" :class="{ grown }" viewBox="0 0 36 36" aria-hidden="true">
      <circle class="track" cx="18" cy="18" :r="size === 'lg' ? 14.5 : 13.5" pathLength="100" />
      <circle
        v-for="seg in segments"
        :key="seg.key"
        class="seg"
        cx="18"
        cy="18"
        :r="size === 'lg' ? 14.5 : 13.5"
        pathLength="100"
        :style="{
          stroke: seg.color,
          strokeDasharray: seg.dash,
          strokeDashoffset: seg.offset,
        }"
      />
    </svg>
    <span v-if="!hideLabel && size === 'lg'" class="lg-center">
      <strong>{{ percent === null ? '0%' : percent + '%' }}</strong>
      <small>{{ percent === null ? '空闲' : '已用' }}</small>
    </span>
  </span>
</template>

<style scoped>
.context-ring {
  position: relative;
  display: inline-grid;
  place-items: center;
  flex-shrink: 0;
}
.context-ring.size-sm {
  width: 24px;
  height: 24px;
}
.context-ring.size-lg {
  width: 98px;
  height: 98px;
}
/* lg 主环内部柔面（参考 CoomiPlus）：让环内不再空洞 */
.context-ring.size-lg::before {
  content: '';
  position: absolute;
  inset: 16%;
  border-radius: 50%;
  background: color-mix(in srgb, var(--fill) 78%, transparent);
  box-shadow: inset 0 1px 2px rgba(23, 32, 54, .05);
}

.ring-svg {
  width: 100%;
  height: 100%;
  transform: rotate(-90deg);
  overflow: visible;
}
.size-lg .ring-svg {
  transform-origin: 50% 50%;
  transition: transform .36s cubic-bezier(.22, 1, .36, 1), opacity .28s ease;
}
.size-lg .ring-svg:not(.grown) {
  transform: rotate(-90deg) scale(.32);
  opacity: .35;
}

.ring-svg circle {
  fill: none;
}
.track {
  stroke: color-mix(in srgb, var(--text) 14%, transparent);
  stroke-width: 3.6;
}
.size-lg .track {
  stroke: color-mix(in srgb, var(--text) 11%, transparent);
  stroke-width: 4;
}
.seg {
  stroke-width: 3.6;
  stroke-linecap: round;
  transition: stroke-dasharray .5s cubic-bezier(.22, 1, .36, 1), stroke-dashoffset .5s cubic-bezier(.22, 1, .36, 1);
}
.size-lg .seg {
  stroke-width: 3.3;
}

.lg-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 1px;
}
.lg-center strong {
  font-family: var(--font-mono);
  font-size: 20px;
  font-weight: 750;
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
  color: var(--text);
}
.tone-warn .lg-center strong { color: var(--warn); }
.tone-danger .lg-center strong { color: var(--danger); }
.lg-center small {
  font-size: 10.5px;
  color: var(--text-3);
}

@media (prefers-reduced-motion: reduce) {
  .seg, .size-lg .ring-svg { transition: none; }
}
</style>
