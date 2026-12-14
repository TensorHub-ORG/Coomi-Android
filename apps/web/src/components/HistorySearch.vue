<script setup lang="ts">
/**
 * 会话历史消息关键词搜索（参考 CoomiPlus）：
 * 快速过滤当前会话中的用户 / AI 消息，安全高亮命中片段，点击直接定位到对应消息块。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { registerOverlay, unregisterOverlay } from '@/bridge/overlayStack'
import CoomiIcon from './CoomiIcon.vue'

export interface SearchItem {
  blockIndex: number
  messageId?: string
  kind: 'user' | 'assistant'
  text: string
}

interface SearchHit extends SearchItem {
  before: string
  match: string
  after: string
}

const props = defineProps<{ items: SearchItem[] }>()
const emit = defineEmits<{ close: []; jump: [blockIndex: number] }>()

const query = ref('')
const inputEl = ref<HTMLInputElement | null>(null)

function onKey(e: KeyboardEvent) {
  if (e.key === 'Escape') emit('close')
}

onMounted(() => {
  requestAnimationFrame(() => inputEl.value?.focus())
  registerOverlay('history-search', () => emit('close'))
  window.addEventListener('keydown', onKey)
})
onBeforeUnmount(() => {
  unregisterOverlay('history-search')
  window.removeEventListener('keydown', onKey)
})

const results = computed<SearchHit[]>(() => {
  const q = query.value.trim()
  if (!q) return []
  const lowerQ = q.toLowerCase()
  const out: SearchHit[] = []
  for (const item of props.items) {
    const collapsed = item.text.replace(/\s+/g, ' ')
    const at = collapsed.toLowerCase().indexOf(lowerQ)
    if (at < 0) continue
    const start = Math.max(0, at - 26)
    const end = Math.min(collapsed.length, at + q.length + 58)
    const before = (start > 0 ? '…' : '') + collapsed.slice(start, at)
    const match = collapsed.slice(at, at + q.length)
    const after = collapsed.slice(at + q.length, end) + (end < collapsed.length ? '…' : '')
    out.push({ ...item, before, match, after })
    if (out.length >= 60) break
  }
  return out
})
</script>

<template>
  <Teleport to="body">
    <div class="hs-mask" @click="emit('close')">
      <div class="hs-panel" role="dialog" aria-modal="true" aria-label="搜索会话历史消息" @click.stop>
        <div class="hs-head">
          <CoomiIcon name="search" :size="16" class="hs-icon" />
          <input
            ref="inputEl"
            v-model="query"
            class="hs-input"
            type="search"
            placeholder="搜索当前会话中的关键词…"
            aria-label="搜索历史消息"
          />
          <span v-if="query.trim()" class="hs-count">{{ results.length }} 条</span>
          <button class="hs-close" aria-label="关闭" @click="emit('close')">
            <CoomiIcon name="close" :size="15" />
          </button>
        </div>
        <p v-if="!query.trim()" class="hs-empty">输入关键词，在当前会话的 {{ items.length }} 条消息中快速定位</p>
        <p v-else-if="!results.length" class="hs-empty">没有匹配「{{ query.trim() }}」的消息</p>
        <div v-else class="hs-list">
          <button
            v-for="(item, i) in results"
            :key="item.blockIndex + ':' + i"
            class="hs-row"
            type="button"
            @click="emit('jump', item.blockIndex)"
          >
            <span class="hs-kind" :class="item.kind">{{ item.kind === 'user' ? '我' : 'AI' }}</span>
            <span class="hs-text">{{ item.before }}<mark>{{ item.match }}</mark>{{ item.after }}</span>
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.hs-mask {
  position: fixed;
  inset: 0;
  z-index: 88;
  display: flex;
  align-items: flex-start;
  justify-content: center;
  padding: calc(var(--safe-top) + 18px) 12px 16px;
  background: color-mix(in srgb, var(--bg) 56%, rgba(15, 21, 34, .25));
  -webkit-backdrop-filter: blur(10px);
  backdrop-filter: blur(10px);
  animation: hs-fade .18s ease both;
}
@keyframes hs-fade { from { opacity: 0; } to { opacity: 1; } }
.hs-panel {
  width: min(94vw, 460px);
  max-height: min(72vh, 560px);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg);
  box-shadow: var(--shadow-2);
  animation: hs-grow .2s cubic-bezier(.22, 1, .36, 1) both;
}
@keyframes hs-grow { from { opacity: 0; transform: translateY(-8px) scale(.97); } to { opacity: 1; transform: none; } }
.hs-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border-bottom: 1px solid var(--border);
}
.hs-icon { flex: none; color: var(--text-3); }
.hs-input {
  flex: 1;
  min-width: 0;
  border: 0;
  background: none;
  outline: none;
  font: inherit;
  font-size: 14px;
  color: var(--text);
}
.hs-count {
  flex: none;
  font-size: 11px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}
.hs-close {
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border-radius: 50%;
  background: var(--fill);
  color: var(--text-2);
}
.hs-close:active { background: var(--fill-press); }
.hs-empty {
  margin: 18px 14px;
  font-size: 12.5px;
  color: var(--text-3);
  text-align: center;
}
.hs-list {
  overflow-y: auto;
  padding: 6px 8px 8px;
}
.hs-list::-webkit-scrollbar-track { margin: 8px 0 12px; }
.hs-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  width: 100%;
  padding: 9px 8px;
  border-radius: 10px;
  text-align: left;
  transition: background .12s ease;
}
.hs-row:active { background: var(--fill-press); }
.hs-kind {
  flex: none;
  margin-top: 2px;
  padding: 1px 6px;
  border-radius: var(--r-pill);
  background: var(--fill-strong);
  color: var(--text-3);
  font-size: 10.5px;
  font-weight: 650;
}
.hs-kind.user { background: var(--blue-soft); color: var(--blue); }
.hs-text {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--text-2);
  overflow-wrap: anywhere;
}
.hs-text mark {
  padding: 0 2px;
  border-radius: 4px;
  background: var(--blue-soft-2);
  color: var(--blue);
  font-weight: 600;
}
@media (prefers-reduced-motion: reduce) {
  .hs-mask, .hs-panel { animation: none; }
}
</style>
