<script setup lang="ts">
/**
 * 消息气泡。
 *
 * 助手消息按段落切块渲染 —— 这是「瀑布流」的关键：
 * 已经写完的段落是稳定 DOM，只有最后一块随 token 重绘，
 * 新段落出现时自己做一次 8px 上浮。整条消息整体重排会闪，切块之后不会。
 * marked 的调用同时被 60ms 节流，流式期间不会一秒解析几十次 markdown。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { AssistantMessage, UserMessage } from '@/stores/viewModel'
import { useSessionStore } from '@/stores/session'
import { useConfigStore } from '@/stores/config'
import { renderMarkdown } from '@/utils/markdown'
import CoomiIcon from './CoomiIcon.vue'
import FileInline from './FileInline.vue'
import AttachmentStrip from './AttachmentStrip.vue'
import { attachmentFromPath } from '@/utils/attachments'

const props = defineProps<{ msg: (AssistantMessage | UserMessage) & { turnId?: string }; inProcess?: boolean }>()
const session = useSessionStore()
const config = useConfigStore()

const RATE = 60
const blocks = ref<string[]>([])
const copied = ref(false)
let timer: ReturnType<typeof setTimeout> | null = null
let last = 0

const isUser = computed(() => props.msg.kind === 'user')
const userAttachments = computed(() => props.msg.kind === 'user' ? (props.msg.attachments ?? []).map(item => typeof item === 'string' ? attachmentFromPath(item) : item) : [])
const isAssistant = computed(() => props.msg.kind === 'assistant')
/** 生命体主动消息（气泡/开场问候）：带生命体标记的渲染样式。 */
const isLife = computed(() => isAssistant.value && (props.msg as AssistantMessage).life === true)
/** 只有最新一条用户消息可编辑重发。 */
const isLastUser = computed(() => isUser.value && session.lastUserMessage === props.msg)
/** 只有最新一条助手消息可回撤。 */
const isLastAssistant = computed(() => isAssistant.value && session.lastAssistantMessage === props.msg)
const streaming = computed(() => props.msg.kind === 'assistant' && props.msg.streaming)
const src = computed(() => props.msg.content)
const showCardFrame = computed(() => config.waterfallCardFrame)
const hasAssistantContent = computed(() =>
  isAssistant.value && (blocks.value.length > 0 || filePaths.value.length > 0 || src.value.trim().length > 0)
)
/** 正在执行中的当前轮次（或过程块内部）的助手消息不显示「复制 / 回撤」，仅最终回复底部展示。 */
const isExecutingTurn = computed(() => {
  if (!isAssistant.value || !session.isBusy) return false
  const activeTurnId = [...session.timeline].reverse().find(item => item.turnId)?.turnId
  if (activeTurnId && props.msg.turnId) return props.msg.turnId === activeTurnId
  const lastUserIdx = session.timeline.map(item => item.kind).lastIndexOf('user')
  const myIdx = session.timeline.indexOf(props.msg)
  return myIdx > lastUserIdx
})
const showAssistantActions = computed(() =>
  isAssistant.value
  && !props.inProcess
  && !streaming.value
  && !isExecutingTurn.value
  && (blocks.value.length > 0 || filePaths.value.length > 0),
)

/** 编辑：把该消息文本回填到输入框，发送时覆盖该轮重新执行。 */
function editUserMessage() {
  const mid = (props.msg as { mid?: string }).mid ?? ''
  session.startEditMessage(mid, props.msg.content, userAttachments.value)
}

/** 回撤：先弹确认，清空该轮执行（含工具过程），回到这轮开始之前。 */
function undoAssistant() {
  const mid = (props.msg as { mid?: string }).mid ?? ''
  session.requestUndo(mid)
}

/**
 * 从助手文本中识别本地文件路径（供 FileInline 渲染为可点击文件卡片）。
 * 兼容绝对路径、相对路径、./ 与 ../ 前缀；相对路径用会话 cwd 拼成绝对路径
 * （引擎 fs 接口只接受绝对路径，此前 ./build/x.apk 会被截断成 /build/x.apk 导致「文件不存在」）。
 */
const filePaths = computed(() => {
  if (props.msg.kind !== 'assistant' || props.msg.streaming) return []
  const seen = new Set<string>()
  const out: string[] = []
  const cwd = session.cwd || ''
  // 匹配路径 token：可带 ./ ../ 前缀或多个目录段，以 文件名.扩展名 结尾。
  const re = /(?:\.{1,2}\/)*(?:[\w.+\-]+\/)+[\w.+\-]+\.[A-Za-z0-9]{1,8}(?=\s|$|[,，。;；)】」"'<>])/g
  for (const m of src.value.matchAll(re)) {
    let p = m[0].trim()
    if (p.length < 8) continue
    if (p.includes('://')) continue
    if (p.startsWith('~/')) continue // 引擎 home 目录未知，跳过避免误导
    // 相对路径拼 cwd；无 cwd 时相对路径无法解析，跳过。
    const full = p.startsWith('/') ? p : (cwd ? cwd + '/' + p : '')
    if (!full.startsWith('/')) continue
    // 规范化：去掉 /./，解析 /../ 与多余斜杠。
    const parts: string[] = []
    for (const seg of full.split('/')) {
      if (seg === '' || seg === '.') continue
      if (seg === '..') parts.pop()
      else parts.push(seg)
    }
    const norm = '/' + parts.join('/')
    if (seen.has(norm)) continue
    seen.add(norm)
    out.push(norm)
    if (out.length >= 8) break
  }
  return out
})

/** 按空行切块，但围栏代码块整体保留。 */
function splitBlocks(text: string): string[] {
  const out: string[] = []
  let buf: string[] = []
  let fence: string | null = null
  const flush = () => {
    const t = buf.join('\n').trim()
    if (t) out.push(t)
    buf = []
  }
  for (const line of text.split('\n')) {
    const m = /^\s*(```+|~~~+)/.exec(line)
    if (fence) {
      buf.push(line)
      if (m && line.trim().startsWith(fence)) { fence = null; flush() }
      continue
    }
    if (m) { flush(); fence = m[1]; buf.push(line); continue }
    if (line.trim() === '') { flush(); continue }
    buf.push(line)
  }
  flush()
  return out
}

function rebuild() {
  blocks.value = splitBlocks(src.value).map(renderMarkdown)
}

function schedule() {
  if (props.msg.kind !== 'assistant') return
  if (!props.msg.streaming) {
    if (timer) { clearTimeout(timer); timer = null }
    last = Date.now()
    rebuild()
    return
  }
  if (timer) return
  const wait = Math.max(0, RATE - (Date.now() - last))
  timer = setTimeout(() => { timer = null; last = Date.now(); rebuild() }, wait)
}

watch(src, schedule, { immediate: true })
watch(streaming, schedule)
onBeforeUnmount(() => { if (timer) clearTimeout(timer) })

async function copyAll() {
  try { await navigator.clipboard.writeText(props.msg.content) } catch { /* 剪贴板不可用就算了 */ }
  copied.value = true
  setTimeout(() => { copied.value = false }, 1400)
}
</script>

<template>
  <div v-if="isUser" class="row user" :class="{ 'morph-pending': (msg as UserMessage).morphing, 'morph-arrived': (msg as UserMessage).morphArrived }" :data-message-id="msg.id">
    <div class="wrap user-wrap">
      <div v-if="msg.content" class="bubble cascade">{{ msg.content }}</div>
      <AttachmentStrip v-if="userAttachments.length" :items="userAttachments" />
      <div class="acts user-acts">
        <button class="act" @click="copyAll">
          <CoomiIcon :name="copied ? 'check' : 'copy'" :size="15" />
          <span>{{ copied ? '已复制' : '复制' }}</span>
        </button>
        <button v-if="isLastUser" class="act" @click="editUserMessage">
          <CoomiIcon name="pencil" :size="15" />
          <span>编辑</span>
        </button>
      </div>
    </div>
  </div>

  <div v-else-if="hasAssistantContent" class="assistant" :class="{ 'response-card': showCardFrame, 'response-flat': !showCardFrame, life: isLife, streaming }">
    <svg v-if="streaming && showCardFrame" class="card-border-tracer" aria-hidden="true"><rect x="1" y="1" pathLength="100" /></svg>
    <div v-if="isLife" class="life-tag"><CoomiIcon name="lifeRings" :size="12" /><span>生命体</span></div>
    <div v-for="(h, i) in blocks" :key="i" class="md blk cascade" v-html="h" />
    <FileInline v-if="filePaths.length" :paths="filePaths" />
    <span v-if="streaming" class="stream-caret" />
    <div v-if="showAssistantActions" class="acts">
      <button class="act" @click="copyAll">
        <CoomiIcon :name="copied ? 'check' : 'copy'" :size="15" />
        <span>{{ copied ? '已复制' : '复制' }}</span>
      </button>
      <button v-if="isLastAssistant" class="act" @click="undoAssistant">
        <CoomiIcon name="arrowLeft" :size="15" />
        <span>回撤</span>
      </button>
    </div>
  </div>
</template>

<style scoped>
.row { display: flex; }
.row.user { justify-content: flex-end; }
.row.user.morph-pending { visibility: hidden; }
.row.user.morph-arrived .bubble { animation: send-drop-settle .3s cubic-bezier(.2,.78,.22,1.24) both; }
  .row.user.morph-arrived .bubble::after {
  content: ''; position: absolute; pointer-events: none; inset: -3px;
  border-radius: 21px 21px 9px 21px;
  background: conic-gradient(from 0deg,
    transparent 0deg, transparent 200deg,
    rgba(255,255,255,.95) 232deg,
    color-mix(in srgb, var(--blue) 70%, #fff) 252deg,
    transparent 292deg, transparent 360deg);
  -webkit-mask: radial-gradient(farthest-side, transparent calc(100% - 6px), #000 calc(100% - 5px));
  mask: radial-gradient(farthest-side, transparent calc(100% - 6px), #000 calc(100% - 5px));
  animation: send-orbit .7s linear both;
}
.row.user.morph-arrived .acts .act { animation: send-action-drop .38s cubic-bezier(.18,.82,.24,1.34) both; }
.row.user.morph-arrived .acts .act:nth-child(2) { animation-delay: .07s; }
@keyframes send-drop-settle { 0% { transform:scale(.82,.62); opacity:.2 } 68% { transform:scale(1.035,.97) } 100% { transform:none; opacity:1 } }
@keyframes send-orbit { 0% { opacity:0; transform:rotate(0deg) scale(1) } 12% { opacity:1 } 86% { opacity:1 } 100% { opacity:0; transform:rotate(360deg) scale(1) } }
@keyframes send-action-drop { 0% { opacity:0; transform:translateX(18px) scale(.45); border-radius:50% } 70% { opacity:1; transform:translateX(-2px) scale(1.06) } 100% { opacity:1; transform:none } }
.bubble {
  position: relative;
  max-width: 100%;
  padding: 10px 15px;
  border-radius: 19px 19px 7px 19px;
  background: var(--user-bubble, var(--blue)); color: var(--user-text, #fff);
  font-size: 15.5px; line-height: 1.55; word-break: break-word;
  white-space: pre-wrap; text-align: left;
}
.bubble::selection,
.bubble *::selection {
  background: var(--user-selection-bg);
  color: var(--user-selection-text);
}
@media (prefers-reduced-motion: reduce) {
  .row.user.morph-arrived .bubble, .row.user.morph-arrived .acts .act { animation: none; }
  .row.user.morph-arrived .bubble::after { display: none; }
}

.assistant { max-width: 100%; color: var(--text); }
.response-card { position:relative;overflow:hidden;min-width:0;padding:12px 13px;border:1px solid var(--border);border-radius:var(--r-card);background:var(--bg);box-shadow:var(--shadow-1); }
.response-card.streaming { border-color:color-mix(in srgb,var(--blue) 32%,var(--border)); }
.response-flat { position:relative;min-width:0;padding:2px 2px;border:0;border-radius:0;background:transparent;box-shadow:none; }
.output-glow { position:absolute;top:0;left:0;right:0;height:2px;overflow:hidden; }
.output-glow i { display:block;width:45%;height:100%;background:linear-gradient(90deg,transparent,var(--blue),transparent);animation:output-travel 1.25s ease-in-out infinite; }
@keyframes output-travel { from{transform:translateX(-110%)} to{transform:translateX(330%)} }
.blk + .blk { margin-top: 10px; }

/* 生命体主动消息：左侧渐变边条 + 柔和底色，弱化“这是一条系统消息”的距离感。 */
.assistant.life { padding: 2px 0 4px; }
.assistant.life .life-tag {
  display: inline-flex; align-items: center; gap: 4px;
  margin: 0 0 6px; padding: 3px 9px 3px 7px;
  border-radius: var(--r-pill);
  background: color-mix(in srgb, var(--accent-soft) 70%, var(--bg));
  color: var(--accent); font-size: 11px; font-weight: 650;
}
.assistant.life .blk {
  padding: 10px 13px;
  border-left: 3px solid color-mix(in srgb, var(--accent) 55%, var(--border));
  border-radius: 4px 13px 13px 4px;
  background: color-mix(in srgb, var(--accent-soft) 30%, var(--bg));
}
.assistant.life .blk + .blk { margin-top: 8px; }

.user-wrap { display: flex; flex-direction: column; align-items: flex-end; max-width: 84%; }
.user-acts { justify-content: flex-end; }
.file-chips { display:flex; flex-wrap:wrap; justify-content:flex-end; gap:6px; margin-top:6px; max-width:100%; }
.file-chip { display:inline-flex; align-items:center; gap:5px; max-width:100%; padding:5px 8px; border:1px solid var(--blue-border); border-radius:9px; background:var(--blue-soft); color:var(--blue); font-size:11.5px; }
.file-chip span { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.acts { display: flex; gap: 4px; margin-top: 8px; }
.act {
  display: inline-flex; align-items: center; gap: 5px;
  height: 30px; padding: 0 10px;
  border: 0; border-radius: var(--r-pill); background: none;
  font-size: 12.5px; color: var(--text-3);
}
.act:active { background: var(--fill); color: var(--blue); }
</style>

