<script setup lang="ts">
/**
 * 左侧箱庭会话抽屉（无控制台版）。
 * - 作为舞台底层的常驻面板，随 ChatView 主窗口推开而显露；
 * - 顶部精简保留：搜索、开启新对话、文件、拓展、任务中心；
 * - 底部整行「设置」入口接管原控制台位置，承载所有应用与主机管理能力。
 */
import { computed, nextTick, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import { useConfigStore } from '@/stores/config'
import { formatSessionTime, useSessionsStore, type SessionMeta } from '@/stores/sessions'
import { GLOBAL_SESSION_ID } from '@/bridge/life'
import { formatCwdShort, pickDirectory } from '@/utils/folderPicker'
import { isDemoMode } from '@/bridge/demoMode'
import CoomiIcon from './CoomiIcon.vue'
import AuxiliarySessionList from './AuxiliarySessionList.vue'

const props = defineProps<{ open: boolean; tablet?: boolean }>()
const emit = defineEmits<{ close: [] }>()

const router = useRouter()
const session = useSessionStore()
const sessions = useSessionsStore()
const config = useConfigStore()

const menuFor = ref<SessionMeta | null>(null)
const renamingId = ref('')
const renameText = ref('')

const isEmpty = computed(() => sessions.groups.length === 0)

/** 当前工作目录简短展示（优先取当前会话绑定目录）。 */
const activeCwd = computed(() => session.cwd || sessions.currentCwd || '')
const cwdLabel = computed(() => (activeCwd.value ? formatCwdShort(activeCwd.value, 24) : ''))

async function changeCwd() {
  const picked = await pickDirectory(activeCwd.value)
  if (!picked) return
  if (isDemoMode()) {
    session.cwd = picked
    sessions.setCurrentCwd(picked)
    return
  }
  await session.setSessionCwd(picked)
}

/** 全局常驻会话：标题跟随生命体开关/名称，未读显示数字徽标，永不消失。 */
const globalMeta = computed(() =>
  sessions.ensure(GLOBAL_SESSION_ID, config.digitalLifeEnabled ? '数字生命体' : '全局对话'),
)
const globalTitle = computed(() => {
  const metaTitle = globalMeta.value.title
  if (session.lifeUnreadName) return session.lifeUnreadName
  if (config.digitalLifeEnabled) {
    return metaTitle && metaTitle !== '新对话' ? metaTitle : '数字生命体'
  }
  return metaTitle && metaTitle !== '新对话' ? metaTitle : '全局对话'
})
const globalRunning = computed(() => sessions.isRunning(GLOBAL_SESSION_ID))
const isGlobalMeta = (m: SessionMeta | null) => m?.id === GLOBAL_SESSION_ID

watch(() => props.open, v => {
  if (!v) {
    menuFor.value = null; renamingId.value = ''
    return
  }
  void sessions.syncFromEngine()
  sessions.refreshRunning()
})

function closeIfMobile() {
  if (!props.tablet) emit('close')
}

function pick(id: string) {
  if (renamingId.value) return
  const parentId = sessions.find(id)?.parentSessionId
  if (parentId) window.dispatchEvent(new CustomEvent('coomi:open-auxiliary', { detail: { parentId, sessionId: id } }))
  else void session.openSession(id)
  closeIfMobile()
}

function startNew() {
  session.newSession()
  closeIfMobile()
}

function closeMenu() { menuFor.value = null }

async function beginRename() {
  const m = menuFor.value
  if (!m) return
  renamingId.value = m.id
  renameText.value = m.title
  menuFor.value = null
  await nextTick()
  const el = document.querySelector<HTMLInputElement>('.drawer-stage .rename')
  el?.focus()
  el?.select()
}

async function commitRename() {
  if (!renamingId.value) return
  const id = renamingId.value
  if (await sessions.rename(id, renameText.value)) renamingId.value = ''
}

async function doPin() {
  if (!menuFor.value) return
  if (await sessions.togglePin(menuFor.value.id)) closeMenu()
}

async function doDelete() {
  if (!menuFor.value) return
  if (menuFor.value.parentSessionId) await sessions.removeAuxiliary(menuFor.value.id)
  else session.deleteSession(menuFor.value.id)
  closeMenu()
}

function go(path: string) {
  closeIfMobile()
  nextTick(() => router.push(path))
}

function formatTokens(n: number): string {
  if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M'
  if (n >= 1_000) return (n / 1_000).toFixed(1) + 'k'
  return String(n)
}
</script>

<template>
  <aside
    class="drawer-stage"
    :class="{ open: open || tablet, tablet }"
    role="navigation"
    aria-label="会话侧边栏"
    :aria-hidden="!open && !tablet"
  >
    <header class="dhead">
      <div class="sfield">
        <CoomiIcon name="search" :size="17" />
        <input v-model="sessions.query" type="text" placeholder="搜索历史会话" enterkeyhint="search" />
        <button v-if="sessions.query" class="clr" aria-label="清空" @click="sessions.query = ''">
          <CoomiIcon name="close" :size="12" />
        </button>
      </div>
    </header>

    <button class="newrow" @click="startNew">
      <span class="nicon"><CoomiIcon name="pencil" :size="17" /></span>
      <span>开启新对话</span>
    </button>

    <div class="entry-grid" aria-label="常用入口">
      <button class="entry" @click="go('/files')">
        <CoomiIcon name="folder" :size="17" />
        <span>文件</span>
      </button>
      <button class="entry" @click="go('/catalog')">
        <CoomiIcon name="cube" :size="17" />
        <span>拓展</span>
      </button>
    </div>

    <button v-if="cwdLabel" class="cwdrow" @click="changeCwd" :title="activeCwd">
      <CoomiIcon name="folder" :size="14" />
      <span class="cwd-text">{{ cwdLabel }}</span>
      <CoomiIcon name="chevronDown" :size="12" />
    </button>

    <button class="taskrow" @click="go('/tasks')">
      <CoomiIcon name="subtask" :size="17" />
      <span>任务中心</span>
      <span v-if="sessions.runningIds.size" class="task-count">{{ sessions.runningIds.size }}</span>
    </button>

    <div class="list">
      <div
        class="row global-row"
        :class="{ cur: session.sessionId === GLOBAL_SESSION_ID }"
        @click="pick(GLOBAL_SESSION_ID)"
      >
        <span class="gicon"><CoomiIcon name="lifeRings" :size="17" /></span>
        <div class="rmain">
          <p class="rtitle">{{ globalTitle }}</p>
          <p class="rmeta">
            <span>{{ formatSessionTime(globalMeta.updatedAt) }}</span>
            <span v-if="session.lifeUnread.length" class="global-badge" aria-label="生命体未读消息">{{ session.lifeUnread.length }}</span>
            <span v-if="globalRunning" class="rspin" aria-label="后台运行中" />
          </p>
        </div>
        <button class="rmore" aria-label="更多" @click.stop="menuFor = globalMeta">
          <CoomiIcon name="more" :size="17" />
        </button>
      </div>
      <AuxiliarySessionList :parent-id="GLOBAL_SESSION_ID" @select="pick" @more="menuFor = $event" />

      <p v-if="isEmpty" class="empty">
        还没有历史会话。<br />随便说点什么，标题会用你的第一句话。
      </p>

      <template v-for="g in sessions.groups" :key="g.label">
        <p class="sec-label">{{ g.label }}</p>
        <div v-for="m in g.items" :key="m.id" class="session-entry">
          <div
            class="row"
            :class="{ cur: m.id === session.sessionId }"
            @click="pick(m.id)"
          >
            <div class="rmain">
              <input
                v-if="renamingId === m.id"
                v-model="renameText"
                class="rename"
                @click.stop
                @keyup.enter="commitRename"
                @blur="commitRename"
              />
              <p v-else class="rtitle">{{ m.title }}</p>
              <p class="rmeta">
                <CoomiIcon v-if="m.pinned" name="pin" :size="11" />
                <span v-if="m.parentSessionId" class="aux-badge">辅助</span>
                <span>{{ formatSessionTime(m.updatedAt) }}</span>
                <template v-if="m.turns">
                  <span>·</span><span>{{ m.turns }} 轮</span>
                </template>
                <template v-if="m.totalTokens">
                  <span>·</span><span class="token-count">{{ formatTokens(m.totalTokens) }} tokens</span>
                </template>
                <span v-if="sessions.isRunning(m.id)" class="rspin" aria-label="后台运行中" />
              </p>
            </div>
            <button class="rmore" aria-label="更多" @click.stop="menuFor = m">
              <CoomiIcon name="more" :size="17" />
            </button>
          </div>
          <AuxiliarySessionList :parent-id="m.id" @select="pick" @more="menuFor = $event" />
        </div>
      </template>
    </div>

    <footer class="dfoot">
      <button class="frow settings-entry" @click="go('/settings')">
        <span class="ficon"><CoomiIcon name="settings" :size="19" /></span>
        <span class="fname">设置</span>
        <CoomiIcon name="chevronRight" :size="15" class="farw" />
      </button>
    </footer>

    <div v-if="menuFor" class="sheet-wrap" @click.self="closeMenu">
      <div class="sheet">
        <p class="sheet-title">{{ menuFor.title }}</p>
        <button class="sheet-item" @click="beginRename">
          <CoomiIcon name="pencil" :size="18" /><span>重命名</span>
        </button>
        <template v-if="!isGlobalMeta(menuFor)">
          <button class="sheet-item" @click="doPin">
            <CoomiIcon name="pin" :size="18" /><span>{{ menuFor.pinned ? '取消置顶' : '置顶' }}</span>
          </button>
          <button class="sheet-item danger" @click="doDelete">
            <CoomiIcon name="trash" :size="18" /><span>删除会话</span>
          </button>
        </template>
        <p v-else class="sheet-hint">全局常驻会话：永远置顶，不可删除</p>
        <button class="sheet-cancel" @click="closeMenu">取消</button>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.drawer-stage {
  position: absolute;
  inset: 0 auto 0 0;
  z-index: 5;
  display: flex;
  flex-direction: column;
  width: var(--drawer-w, min(82vw, 320px));
  padding-top: var(--safe-top);
  background: var(--page);
  pointer-events: none;
  opacity: 0;
  transform: translateX(-14px);
  transition: opacity .28s cubic-bezier(.22, .68, .19, 1), transform .34s cubic-bezier(.22, .68, .19, 1);
}
.drawer-stage.open {
  pointer-events: auto;
  opacity: 1;
  transform: none;
}
.drawer-stage.tablet {
  position: relative;
  flex-shrink: 0;
  z-index: 6;
  border-right: 1px solid var(--border);
  pointer-events: auto;
  opacity: 1;
  transform: none;
}

.dhead { display: flex; align-items: center; gap: 6px; padding: 8px 12px 4px; }
.sfield {
  flex: 1; display: flex; align-items: center; gap: 7px;
  height: 35px; padding: 0 10px 0 11px;
  border-radius: var(--r-pill); background: var(--bg);
  border: 1px solid var(--border); color: var(--text-3);
}
.sfield input {
  flex: 1; min-width: 0; border: 0; background: none; outline: none;
  font: inherit; font-size: 14px; color: var(--text);
}
.sfield input::placeholder { color: var(--text-3); }
.clr {
  display: grid; place-items: center; width: 18px; height: 18px;
  border: 0; border-radius: 50%; background: var(--border-strong); color: #fff;
}

.newrow {
  display: flex; align-items: center; gap: 9px;
  margin: 2px 12px 4px; padding: 6px 8px;
  border: 0; border-radius: var(--r-md); background: none;
  font-size: 14.5px; font-weight: 600; color: var(--blue);
}
.newrow:active { background: var(--fill); }
.nicon {
  display: grid; place-items: center; width: 26px; height: 26px;
  border-radius: 50%; background: var(--blue-soft);
}

.entry-grid {
  display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 7px;
  margin: 0 12px 5px;
}
.entry {
  display: flex; align-items: center; gap: 7px; min-width: 0; min-height: 36px;
  padding: 5px 10px; border: 1px solid var(--border); border-radius: var(--r-md);
  background: var(--bg); color: var(--text-2); text-align: left; font-size: 13px; font-weight: 500;
}
.entry span { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.entry:active { background: var(--fill-press); color: var(--blue); }

.cwdrow {
  display: flex; align-items: center; gap: 6px;
  margin: 0 12px 3px; padding: 4px 9px;
  border: 0; border-radius: var(--r-sm); background: color-mix(in srgb, var(--text) 4%, transparent);
  color: var(--text-3); font-size: 11.5px; text-align: left;
}
.cwdrow:active { background: var(--fill); }
.cwd-text {
  flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  font-family: var(--font-mono);
}

.taskrow {
  display: flex; align-items: center; gap: 8px;
  margin: 0 12px 4px; min-height: 34px; padding: 5px 9px;
  border-radius: var(--r-md); color: var(--text-2); font-size: 13.5px; text-align: left;
}
.taskrow:active { background: var(--fill); }
.task-count {
  margin-left: auto; min-width: 20px; padding: 1px 6px;
  border-radius: var(--r-pill); background: var(--blue); color: #fff;
  font-size: 11px; text-align: center;
}

.list { flex: 1; overflow-y: auto; padding: 2px 10px 8px; -webkit-overflow-scrolling: touch; }
.list::-webkit-scrollbar-track { margin-block: 6px; }
.list .sec-label {
  margin: 8px 0 2px;
  padding: 0 6px 2px;
  font-size: 11px;
  line-height: 1.2;
}
.empty { margin: 20px 10px; font-size: 13px; line-height: 1.7; color: var(--text-3); }

.session-entry + .session-entry { margin-top: 1px; }
.row {
  display: flex; align-items: center; gap: 4px;
  min-height: 36px; padding: 4px 4px 4px 9px; border-radius: 9px;
}
.row:active { background: var(--fill); }
.row.cur { background: var(--blue-soft); }
.rmain { flex: 1; min-width: 0; }
.rtitle {
  margin: 0;
  font-size: 13.5px; line-height: 1.28; color: var(--text);
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
.row.cur .rtitle { color: var(--blue); font-weight: 600; }
.rmeta {
  display: flex; align-items: center; gap: 4px; margin: 1px 0 0;
  font-size: 11px; line-height: 1.22; color: var(--text-3);
}
.rspin {
  flex: none; width: 9px; height: 9px; border-radius: 50%;
  border: 2px solid var(--blue-soft); border-top-color: var(--blue);
  animation: coomi-rspin 0.9s linear infinite;
}
@keyframes coomi-rspin { to { transform: rotate(360deg); } }

.global-row .gicon {
  flex: none; display: grid; place-items: center;
  width: 26px; height: 26px; margin-right: 4px;
  border-radius: 50%; color: var(--accent);
  background: color-mix(in srgb, var(--accent-soft) 60%, var(--bg));
}
.global-badge {
  display: inline-grid; place-items: center;
  min-width: 15px; height: 15px; padding: 0 4px;
  border-radius: 8px; background: var(--accent); color: #fff;
  font-size: 10px; font-weight: 650; line-height: 1;
}
.sheet-hint { margin: 0; padding: 12px 14px; color: var(--text-3); font-size: 12px; }
.rename {
  width: 100%; padding: 3px 6px;
  border: 1px solid var(--blue-border); border-radius: var(--r-sm);
  background: var(--bg); outline: none;
  font: inherit; font-size: 13.5px; color: var(--text);
}
.rmore {
  display: grid; place-items: center; width: 26px; height: 26px;
  border: 0; border-radius: 50%; background: none; color: var(--text-3);
}

.dfoot {
  border-top: 1px solid var(--border);
  padding: 6px 12px calc(6px + var(--safe-bottom));
  background: var(--page);
}
.frow.settings-entry {
  display: flex; align-items: center; gap: 9px;
  width: 100%; min-height: 40px; padding: 6px 10px;
  border: 1px solid var(--border); border-radius: var(--r-md); background: var(--bg);
  color: var(--text);
}
.frow.settings-entry:active { background: var(--fill); }
.ficon {
  display: grid; place-items: center; width: 27px; height: 27px;
  border-radius: var(--r-sm); background: var(--blue-soft); color: var(--blue);
}
.fname { flex: 1; text-align: left; font-size: 14px; font-weight: 600; color: var(--text); }
.farw { color: var(--text-3); }

.sheet-wrap {
  position: fixed; inset: 0; z-index: 80;
  display: flex; align-items: flex-end;
  background: rgba(17, 22, 31, .34);
}
.sheet {
  width: 100%; padding: 4px 10px calc(10px + var(--safe-bottom));
  background: var(--bg); border-radius: 18px 18px 0 0;
  box-shadow: var(--shadow-sheet);
  animation: rise .22s cubic-bezier(.22, .68, .19, 1) both;
}
@keyframes rise { from { transform: translateY(18px); opacity: .5; } to { transform: none; opacity: 1; } }
.sheet-title {
  padding: 12px 12px 8px; font-size: 12.5px; color: var(--text-3);
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
.sheet-item {
  display: flex; align-items: center; gap: 12px;
  width: 100%; height: 50px; padding: 0 12px;
  border: 0; border-radius: var(--r-md); background: none;
  font-size: 15.5px; color: var(--text);
}
.sheet-item:active { background: var(--fill); }
.sheet-item.danger { color: var(--danger); }
.sheet-cancel {
  width: 100%; height: 48px; margin-top: 6px;
  border: 0; border-radius: var(--r-md); background: var(--fill);
  font-size: 15.5px; font-weight: 600; color: var(--text-2);
}
.token-count { color: var(--blue); font-variant-numeric: tabular-nums; }
</style>
