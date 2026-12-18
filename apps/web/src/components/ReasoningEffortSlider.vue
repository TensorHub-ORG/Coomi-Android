<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { ReasoningEffort } from '@/protocol/commands'

export interface ReasoningOption {
  value: ReasoningEffort
  label: string
}

const props = withDefaults(defineProps<{
  modelValue: ReasoningEffort
  options: ReadonlyArray<ReasoningOption>
  compact?: boolean
}>(), {
  compact: false,
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: ReasoningEffort): void
}>()

const EFFORT_PARTICLES: Record<ReasoningEffort, number> = {
  off: 0,
  auto: 3,
  low: 2,
  medium: 4,
  high: 6,
  xhigh: 8,
}

const railEl = ref<HTMLElement | null>(null)
const dragging = ref(false)
const dragRatio = ref<number | null>(null)
const rippleKey = ref(0)

const activeIndex = computed(() => {
  const idx = props.options.findIndex(o => o.value === props.modelValue)
  return idx >= 0 ? idx : 0
})

const activeEffort = computed<ReasoningEffort>(() =>
  props.options[activeIndex.value]?.value ?? props.modelValue ?? 'auto',
)

const stopCount = computed(() => Math.max(1, props.options.length))

const snappedRatio = computed(() =>
  stopCount.value <= 1 ? 0 : activeIndex.value / (stopCount.value - 1),
)

const visualRatio = computed(() =>
  dragging.value && dragRatio.value !== null ? dragRatio.value : snappedRatio.value,
)

const particleCount = computed(() => EFFORT_PARTICLES[activeEffort.value] ?? 0)

watch(() => props.modelValue, () => {
  rippleKey.value += 1
})

function selectIndex(index: number) {
  const clamped = Math.max(0, Math.min(props.options.length - 1, index))
  const next = props.options[clamped]
  if (next && next.value !== props.modelValue) {
    emit('update:modelValue', next.value)
  }
}

function ratioFromClientX(clientX: number): number {
  const el = railEl.value
  if (!el) return snappedRatio.value
  const rect = el.getBoundingClientRect()
  if (rect.width <= 0) return snappedRatio.value
  return Math.max(0, Math.min(1, (clientX - rect.left) / rect.width))
}

function indexFromRatio(ratio: number): number {
  if (stopCount.value <= 1) return 0
  return Math.round(ratio * (stopCount.value - 1))
}

function onPointerDown(e: PointerEvent) {
  if (e.button !== 0 && e.pointerType === 'mouse') return
  const target = e.currentTarget as HTMLElement | null
  target?.setPointerCapture?.(e.pointerId)
  dragging.value = true
  const r = ratioFromClientX(e.clientX)
  dragRatio.value = r
  selectIndex(indexFromRatio(r))
}

function onPointerMove(e: PointerEvent) {
  if (!dragging.value) return
  const r = ratioFromClientX(e.clientX)
  dragRatio.value = r
  selectIndex(indexFromRatio(r))
}

function endDrag(e: PointerEvent) {
  if (!dragging.value) return
  const target = e.currentTarget as HTMLElement | null
  if (target?.hasPointerCapture?.(e.pointerId)) {
    target.releasePointerCapture(e.pointerId)
  }
  dragging.value = false
  dragRatio.value = null
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'ArrowLeft' || e.key === 'ArrowDown') {
    e.preventDefault()
    selectIndex(activeIndex.value - 1)
  } else if (e.key === 'ArrowRight' || e.key === 'ArrowUp') {
    e.preventDefault()
    selectIndex(activeIndex.value + 1)
  } else if (e.key === 'Home') {
    e.preventDefault()
    selectIndex(0)
  } else if (e.key === 'End') {
    e.preventDefault()
    selectIndex(props.options.length - 1)
  }
}
</script>

<template>
  <div
    class="effort-slider"
    :class="{ dragging, compact }"
    :data-effort="activeEffort"
    :style="{
      '--stops': stopCount,
      '--ratio': visualRatio,
    }"
  >
    <div
      class="track-hit"
      role="slider"
      tabindex="0"
      aria-label="推理强度"
      :aria-valuemin="0"
      :aria-valuemax="Math.max(0, options.length - 1)"
      :aria-valuenow="activeIndex"
      :aria-valuetext="options[activeIndex]?.label ?? ''"
      @pointerdown="onPointerDown"
      @pointermove="onPointerMove"
      @pointerup="endDrag"
      @pointercancel="endDrag"
      @keydown="onKeydown"
    >
      <div ref="railEl" class="rail">
        <!-- 底层静谧轨道线 -->
        <span class="rail-base" aria-hidden="true" />

        <!-- 动态能量填充线 + 流动高光 -->
        <span class="rail-fill" aria-hidden="true">
          <span v-if="activeEffort !== 'off'" class="rail-shimmer" />
        </span>

        <!-- 等距档位节点 -->
        <span
          v-for="(item, idx) in options"
          :key="item.value"
          class="rail-dot"
          :class="{
            passed: idx < activeIndex,
            active: idx === activeIndex,
          }"
          :style="{ left: stopCount > 1 ? `${(idx / (stopCount - 1)) * 100}%` : '0%' }"
          aria-hidden="true"
        />

        <!-- 发光弹性滑块 + 粒子升腾场 + 切换涟漪 -->
        <span class="thumb-anchor" aria-hidden="true">
          <span v-if="particleCount > 0" class="thumb-particles">
            <i v-for="n in particleCount" :key="n" class="spark" />
          </span>
          <span :key="rippleKey" class="thumb-ripple" />
          <span class="thumb-halo" />
          <span class="thumb-knob">
            <span class="thumb-core" />
          </span>
        </span>
      </div>
    </div>

    <div class="labels" role="group" aria-label="推理强度档位">
      <button
        v-for="(item, idx) in options"
        :key="item.value"
        type="button"
        class="stop-label"
        :class="{ active: idx === activeIndex, passed: idx < activeIndex }"
        @click="selectIndex(idx)"
      >
        <span>{{ item.label }}</span>
      </button>
    </div>
  </div>
</template>

<style scoped>
.effort-slider {
  --effort-accent: var(--blue);
  --effort-fill: linear-gradient(90deg, color-mix(in srgb, var(--blue) 70%, transparent), var(--blue));
  --effort-glow: color-mix(in srgb, var(--blue) 45%, transparent);
  --effort-shimmer-speed: 2.8s;
  --effort-shimmer-alpha: 0.42;
  --effort-halo-opacity: 0.4;
  --spark-size: 2.4px;
  --spark-glow: 5px;
  --spark-alpha: 0.58;
  --spark-rise: -13px;
  --spark-speed: 2.4s;
  --inset: calc(50% / var(--stops, 6));

  position: relative;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px 0 2px;
  user-select: none;
  -webkit-user-select: none;
}

.effort-slider.compact {
  padding: 4px 0 0;
}

/* ── 6 档能量色谱与节奏 ── */
.effort-slider[data-effort='off'] {
  --effort-accent: var(--text-3);
  --effort-fill: var(--text-3);
  --effort-glow: transparent;
  --effort-halo-opacity: 0;
}

.effort-slider[data-effort='auto'] {
  --effort-accent: var(--blue);
  --effort-fill: linear-gradient(90deg, color-mix(in srgb, var(--blue) 56%, var(--bg)), var(--blue));
  --effort-glow: color-mix(in srgb, var(--blue) 42%, transparent);
  --effort-shimmer-speed: 3.1s;
  --effort-shimmer-alpha: 0.36;
  --effort-halo-opacity: 0.36;
  --spark-size: 2.2px;
  --spark-glow: 4px;
  --spark-alpha: 0.5;
  --spark-rise: -11px;
  --spark-speed: 2.7s;
}

.effort-slider[data-effort='low'] {
  --effort-accent: color-mix(in srgb, var(--blue) 80%, #38bdf8);
  --effort-fill: linear-gradient(90deg, color-mix(in srgb, var(--blue) 48%, #38bdf8), color-mix(in srgb, var(--blue) 82%, #38bdf8));
  --effort-glow: color-mix(in srgb, #38bdf8 40%, transparent);
  --effort-shimmer-speed: 3.3s;
  --effort-shimmer-alpha: 0.32;
  --effort-halo-opacity: 0.32;
  --spark-size: 2px;
  --spark-glow: 4px;
  --spark-alpha: 0.42;
  --spark-rise: -9px;
  --spark-speed: 3.0s;
}

.effort-slider[data-effort='medium'] {
  --effort-accent: var(--blue);
  --effort-fill: linear-gradient(90deg, color-mix(in srgb, var(--blue) 68%, #38bdf8), var(--blue));
  --effort-glow: color-mix(in srgb, var(--blue) 50%, transparent);
  --effort-shimmer-speed: 2.4s;
  --effort-shimmer-alpha: 0.48;
  --effort-halo-opacity: 0.48;
  --spark-size: 2.4px;
  --spark-glow: 5px;
  --spark-alpha: 0.62;
  --spark-rise: -12px;
  --spark-speed: 2.4s;
}

.effort-slider[data-effort='high'] {
  --effort-accent: color-mix(in srgb, var(--blue) 68%, #6366f1);
  --effort-fill: linear-gradient(90deg, var(--blue) 0%, color-mix(in srgb, var(--blue) 62%, #7c3aed) 100%);
  --effort-glow: color-mix(in srgb, #6366f1 56%, transparent);
  --effort-shimmer-speed: 1.85s;
  --effort-shimmer-alpha: 0.62;
  --effort-halo-opacity: 0.66;
  --spark-size: 2.8px;
  --spark-glow: 6px;
  --spark-alpha: 0.78;
  --spark-rise: -15px;
  --spark-speed: 1.95s;
}

.effort-slider[data-effort='xhigh'] {
  --effort-accent: var(--orange);
  --effort-fill: linear-gradient(
    90deg,
    var(--blue) 0%,
    color-mix(in srgb, var(--blue) 42%, var(--orange)) 56%,
    var(--orange) 100%
  );
  --effort-glow: color-mix(in srgb, var(--orange) 65%, transparent);
  --effort-shimmer-speed: 1.38s;
  --effort-shimmer-alpha: 0.76;
  --effort-halo-opacity: 0.86;
  --spark-size: 3.1px;
  --spark-glow: 8px;
  --spark-alpha: 0.92;
  --spark-rise: -18px;
  --spark-speed: 1.55s;
}

/* ── 触控轨道区 ── */
.track-hit {
  position: relative;
  height: 30px;
  display: flex;
  align-items: center;
  touch-action: none;
  cursor: pointer;
  outline: none;
}

.track-hit:focus-visible .thumb-knob {
  box-shadow: 0 0 0 4px color-mix(in srgb, var(--effort-accent) 28%, transparent);
}

.rail {
  position: relative;
  width: calc(100% - var(--inset) * 2);
  margin: 0 auto;
  height: 4px;
}

.rail-base {
  position: absolute;
  inset: 0;
  border-radius: 999px;
  background: color-mix(in srgb, var(--border-strong) 82%, transparent);
}

.rail-fill {
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: calc(var(--ratio, 0) * 100%);
  border-radius: 999px;
  background: var(--effort-fill);
  box-shadow: 0 0 10px var(--effort-glow);
  overflow: hidden;
  transition: width 260ms cubic-bezier(0.22, 1.18, 0.36, 1), background 220ms ease, box-shadow 220ms ease;
}

.effort-slider.dragging .rail-fill {
  transition: background 220ms ease, box-shadow 220ms ease;
}

.rail-shimmer {
  position: absolute;
  inset: 0;
  background: linear-gradient(
    90deg,
    transparent 0%,
    rgba(255, 255, 255, var(--effort-shimmer-alpha)) 50%,
    transparent 100%
  );
  background-size: 55% 100%;
  background-repeat: no-repeat;
  animation: effort-rail-flow var(--effort-shimmer-speed) ease-in-out infinite;
}

/* ── 轨道节点 ── */
.rail-dot {
  position: absolute;
  top: 50%;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  transform: translate(-50%, -50%);
  background: var(--bg);
  border: 1.5px solid color-mix(in srgb, var(--text-3) 55%, var(--border-strong));
  transition: border-color 180ms ease, background 180ms ease, transform 180ms ease, opacity 160ms ease;
  pointer-events: none;
}

.rail-dot.passed {
  background: color-mix(in srgb, var(--effort-accent) 92%, white);
  border-color: var(--effort-accent);
  transform: translate(-50%, -50%) scale(0.92);
}

.rail-dot.active {
  opacity: 0;
}

/* ── 弹性发光滑块 + 粒子场 ── */
.thumb-anchor {
  position: absolute;
  top: 50%;
  left: calc(var(--ratio, 0) * 100%);
  width: 0;
  height: 0;
  pointer-events: none;
  transition: left 260ms cubic-bezier(0.22, 1.24, 0.36, 1);
}

.effort-slider.dragging .thumb-anchor {
  transition: none;
}

.thumb-halo {
  position: absolute;
  left: -13px;
  top: -13px;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: radial-gradient(circle, var(--effort-glow) 0%, transparent 72%);
  opacity: var(--effort-halo-opacity);
  animation: effort-halo-breathe 2.4s ease-in-out infinite;
}

.effort-slider[data-effort='off'] .thumb-halo {
  animation: none;
  opacity: 0;
}

.thumb-ripple {
  position: absolute;
  left: -9px;
  top: -9px;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  border: 1.5px solid var(--effort-accent);
  opacity: 0;
  animation: effort-thumb-ripple 440ms cubic-bezier(0.16, 1, 0.3, 1) forwards;
}

.thumb-knob {
  position: absolute;
  left: -8px;
  top: -8px;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: var(--bg);
  border: 2.2px solid var(--effort-accent);
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.16), 0 0 10px var(--effort-glow);
  display: grid;
  place-items: center;
  transition: transform 180ms cubic-bezier(0.22, 1.28, 0.36, 1), border-color 200ms ease, box-shadow 200ms ease;
}

.thumb-core {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--effort-accent);
  transition: background 200ms ease, transform 180ms ease;
}

.effort-slider[data-effort='off'] .thumb-core {
  transform: scale(0.6);
  opacity: 0.65;
}

.effort-slider.dragging .thumb-knob {
  transform: scale(1.22);
}

/* ── 滑块局部升腾能量粒子 ── */
.thumb-particles {
  position: absolute;
  left: -24px;
  top: -20px;
  width: 48px;
  height: 28px;
  overflow: visible;
  pointer-events: none;
}

.spark {
  position: absolute;
  left: var(--px);
  top: var(--py);
  width: var(--spark-size);
  height: var(--spark-size);
  border-radius: 50%;
  background: color-mix(in srgb, var(--effort-accent) 78%, white);
  box-shadow: 0 0 var(--spark-glow) var(--effort-glow);
  opacity: 0;
  animation: effort-spark-rise var(--spark-speed) ease-in-out infinite;
}

.spark:nth-child(1) { --px: 26%; --py: 68%; --dx: -4px; animation-delay: -0.15s; }
.spark:nth-child(2) { --px: 72%; --py: 64%; --dx: 4px; animation-delay: -0.85s; }
.spark:nth-child(3) { --px: 48%; --py: 72%; --dx: -1.5px; animation-delay: -1.45s; }
.spark:nth-child(4) { --px: 18%; --py: 58%; --dx: -5px; animation-delay: -0.55s; }
.spark:nth-child(5) { --px: 80%; --py: 56%; --dx: 5px; animation-delay: -1.15s; }
.spark:nth-child(6) { --px: 58%; --py: 62%; --dx: 2.5px; animation-delay: -0.35s; }
.spark:nth-child(7) { --px: 36%; --py: 54%; --dx: -3px; animation-delay: -1.65s; }
.spark:nth-child(8) { --px: 64%; --py: 70%; --dx: 3.5px; animation-delay: -0.95s; }

/* ── 底部刻度文字 ── */
.labels {
  display: grid;
  grid-template-columns: repeat(var(--stops, 6), minmax(0, 1fr));
  align-items: center;
}

.stop-label {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 22px;
  padding: 0 2px;
  font-size: 11.5px;
  font-weight: 500;
  color: var(--text-3);
  white-space: nowrap;
  transition: color 180ms ease, transform 180ms cubic-bezier(0.22, 1.2, 0.36, 1), font-weight 180ms ease;
}

.stop-label.passed {
  color: var(--text-2);
}

.stop-label.active {
  color: var(--effort-accent);
  font-weight: 650;
  transform: translateY(-0.5px);
}

.stop-label:active {
  transform: scale(0.94);
}

/* ── 动效关键帧 ── */
@keyframes effort-rail-flow {
  0% { background-position: -90% 0; }
  100% { background-position: 190% 0; }
}

@keyframes effort-halo-breathe {
  0%, 100% { transform: scale(0.88); opacity: calc(var(--effort-halo-opacity) * 0.65); }
  50% { transform: scale(1.16); opacity: var(--effort-halo-opacity); }
}

@keyframes effort-thumb-ripple {
  0% { transform: scale(0.85); opacity: 0.72; }
  100% { transform: scale(2.15); opacity: 0; }
}

@keyframes effort-spark-rise {
  0% { opacity: 0; transform: translate3d(0, 3px, 0) scale(0.45); }
  22% { opacity: var(--spark-alpha); }
  58% { opacity: calc(var(--spark-alpha) * 0.85); transform: translate3d(var(--dx), var(--spark-rise), 0) scale(1.05); }
  100% { opacity: 0; transform: translate3d(calc(var(--dx) * 1.45), calc(var(--spark-rise) * 1.45), 0) scale(0.4); }
}

/* ── 尊重全局关闭动画与系统减弱动效 ── */
/* 注意：Vue <style scoped> 中不能写 `:global([attr]) .local`（会被 SFC 编译器截断成 `[attr]` 导致整页 opacity:0 白屏），
 * 必须使用 `:root[data-all-animations-off] .local` 让编译器正确保留局部作用域属性。 */
:root[data-all-animations-off] .rail-fill,
:root[data-all-animations-off] .thumb-anchor,
:root[data-all-animations-off] .thumb-knob,
:root[data-all-animations-off] .stop-label {
  transition: none !important;
}

:root[data-all-animations-off] .rail-shimmer,
:root[data-all-animations-off] .thumb-halo,
:root[data-all-animations-off] .thumb-ripple,
:root[data-all-animations-off] .spark {
  animation: none !important;
  opacity: 0 !important;
}

@media (prefers-reduced-motion: reduce) {
  .rail-fill,
  .thumb-anchor,
  .thumb-knob,
  .stop-label {
    transition-duration: 0.01ms !important;
  }
  .rail-shimmer,
  .thumb-halo,
  .thumb-ripple,
  .spark {
    animation: none !important;
  }
  .spark { opacity: 0.25; }
}
</style>
