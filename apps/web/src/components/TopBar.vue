<script setup lang="ts">
/**
 * 顶栏：左侧圆形抽屉按钮 / 居中模型切换胶囊 / 右侧分段用量圆环与扇形快捷工具带。
 * 参考 CoomiPlus 视觉：去掉生硬底线，改半透明毛玻璃 + 柔滑底缘渐变融合消息流；
 * 忙的时候底边跑一条 2px 蓝色扫光，让「正在干活」在最顶层清晰可见。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useConfigStore, displayModelName } from '@/stores/config'
import { useSessionStore } from '@/stores/session'
import { useConnectionStore } from '@/stores/connection'
import { apiGet } from '@/bridge/http'
import { registerOverlay, unregisterOverlay } from '@/bridge/overlayStack'
import { pickDirectory } from '@/utils/folderPicker'
import CoomiIcon from './CoomiIcon.vue'
import ContextTools from './ContextTools.vue'
import UsageDetails from './UsageDetails.vue'

const emit = defineEmits<{ menu: []; search: [] }>()
const props = defineProps<{ floating?: boolean }>()

const config = useConfigStore()
const session = useSessionStore()
const connection = useConnectionStore()
const modelOpen = ref(false)

watch(modelOpen, open => {
  if (open) registerOverlay('model-picker', () => { modelOpen.value = false })
  else unregisterOverlay('model-picker')
})

interface PickerItem { providerId: string; provider: string; model: string }
const providerGroups = computed(() => {
  const list: Array<{ providerId: string; provider: string; caps: { text: PickerItem[]; vision: PickerItem[]; image: PickerItem[] } }> = []
  for (const provider of [...config.providers].sort((a, b) => Number(b.id === config.activeId) - Number(a.id === config.activeId))) {
    const caps = { text: [] as PickerItem[], vision: [] as PickerItem[], image: [] as PickerItem[] }
    for (const model of new Set([...(provider.models ?? []), provider.model].filter(Boolean))) {
      const capabilities = provider.capabilityOverrides?.[model!]
      const item = { providerId: provider.id, provider: provider.name, model: model! }
      if (capabilities?.text ?? true) caps.text.push(item)
      if (capabilities?.vision ?? false) caps.vision.push(item)
      if (capabilities?.image_generation ?? false) caps.image.push(item)
    }
    if (caps.text.length + caps.vision.length + caps.image.length > 0) {
      list.push({ providerId: provider.id, provider: provider.name, caps })
    }
  }
  return list
})
const CAP_SECTIONS: Array<{ key: 'text' | 'vision' | 'image'; label: string }> = [
  { key: 'text', label: '文本模型' },
  { key: 'vision', label: '图像理解' },
  { key: 'image', label: '图像生成' },
]
const activeProviderId = ref('')
const activeProvider = computed(() => providerGroups.value.find(group => group.providerId === activeProviderId.value) ?? providerGroups.value[0])
const usagePercent = computed(() => Math.min(100, Math.max(0, Math.round((session.usage?.contextRatio ?? 0) * 100))))

function choose(providerId: string, model: string) {
  session.selectModel(providerId, model)
  modelOpen.value = false
}

// ── 运行环境（来自 /api/runtime/doctor 真检测）──
interface RuntimeDoctor {
  runtime: { backend?: string; status?: string; active_version?: string | null; error?: string | null }
  facts?: {
    backend?: string; sh?: boolean; python?: string | null; git?: string | null
    node?: string | null; curl?: string | null; workspace?: boolean; tmp_writable?: boolean
  } | null
  termux_available?: boolean
}
const runtimeInfo = ref<RuntimeDoctor | null>(null)
const envBadgeClass = computed(() => {
  const runtime = runtimeInfo.value?.runtime
  if (runtime?.status === 'ready' && runtimeInfo.value?.facts?.sh) return 'ok'
  if (runtime?.status === 'ready') return 'warn'
  if (runtimeInfo.value?.termux_available) return 'warn'
  return 'down'
})
const envBadgeLabel = computed(() => {
  const doctor = runtimeInfo.value
  const runtime = doctor?.runtime
  if (runtime?.status === 'ready') {
    const version = runtime.active_version ?? ''
    const system = version.includes('ubuntu') ? 'Ubuntu 24.04' : version.includes('debian') ? 'Debian 12' : 'Linux'
    return doctor?.facts?.sh ? `${system} · proot` : '环境异常'
  }
  if (doctor?.termux_available) return 'Termux 降级'
  return '运行环境未就绪'
})
const envDetail = computed(() => {
  const facts = runtimeInfo.value?.facts
  if (!facts) return ''
  const parts: string[] = []
  if (facts.python) parts.push(`python ${facts.python.replace(/^Python /, '')}`)
  if (facts.git) parts.push(`git ${facts.git.replace(/^git version /, '')}`)
  if (facts.node) parts.push(`node ${facts.node}`)
  if (facts.workspace !== false) parts.push('/workspace ✓')
  return parts.join(' · ')
})

function onDrawerState(event: Event) {
  if ((event as CustomEvent<{ open?: boolean }>).detail?.open) {
    modelOpen.value = false
  }
}

function toggleModel() {
  modelOpen.value = !modelOpen.value
  if (modelOpen.value) {
    const selected = providerGroups.value.find(group => group.providerId === config.currentProviderId)
    activeProviderId.value = selected?.providerId ?? providerGroups.value[0]?.providerId ?? ''
  }
}

async function openPathPicker() {
  const picked = await pickDirectory(session.cwd || '')
  if (!picked) return
  await session.setSessionCwd(picked)
}

onMounted(async () => {
  window.addEventListener('coomi:drawer-state', onDrawerState)
  window.addEventListener('coomi:open-model-picker', toggleModel)
  try {
    runtimeInfo.value = await apiGet<RuntimeDoctor>('/api/runtime/doctor')
  } catch {
    runtimeInfo.value = null
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('coomi:drawer-state', onDrawerState)
  window.removeEventListener('coomi:open-model-picker', toggleModel)
  unregisterOverlay('model-picker')
})
</script>

<template>
  <header class="topbar">
    <button class="icon-btn" aria-label="会话历史" @click="$emit('menu')">
      <CoomiIcon name="menu" :size="19" />
    </button>

    <button class="center" :aria-expanded="modelOpen" @click="toggleModel">
      <span class="model">{{ displayModelName(config.currentModel) }}</span>
      <span v-if="connection.demo" class="demo">演示</span>
      <span v-if="config.planMode" class="plan">计划</span>
      <CoomiIcon name="chevronDown" :size="13" class="caret" />
    </button>

    <Teleport to="body">
      <Transition name="model-scrim">
        <button v-if="modelOpen" class="model-scrim" aria-label="关闭模型选择" @click="modelOpen = false" />
      </Transition>
      <Transition name="model-menu">
        <div v-if="modelOpen" class="model-menu">
          <div v-if="providerGroups.length" class="model-tabs" role="tablist" aria-label="按供应商分类">
            <button
              v-for="group in providerGroups"
              :key="group.providerId"
              role="tab"
              :aria-selected="activeProvider?.providerId === group.providerId"
              :class="{ active: activeProvider?.providerId === group.providerId }"
              @click="activeProviderId = group.providerId"
            >{{ group.provider }}</button>
          </div>
          <section class="model-list" role="tabpanel">
            <template v-if="activeProvider">
              <template v-for="cap in CAP_SECTIONS" :key="cap.key">
                <template v-if="activeProvider.caps[cap.key].length">
                  <p class="cap-label">{{ cap.label }}</p>
                  <button
                    v-for="item in activeProvider.caps[cap.key]"
                    :key="item.providerId + ':' + item.model"
                    class="model-row"
                    :class="{ selected: item.providerId === config.currentProviderId && item.model === config.currentModel }"
                    @click="choose(item.providerId, item.model)"
                  >
                    <span><b>{{ displayModelName(item.model) }}</b></span>
                    <CoomiIcon v-if="item.providerId === config.currentProviderId && item.model === config.currentModel" name="check" :size="15" />
                  </button>
                </template>
              </template>
            </template>
            <p v-if="!activeProvider || (activeProvider.caps.text.length + activeProvider.caps.vision.length + activeProvider.caps.image.length === 0)" class="model-empty">
              {{ providerGroups.length ? '该供应商暂无可用模型' : '暂无已配置供应商' }}
            </p>
          </section>
        </div>
      </Transition>
    </Teleport>

    <ContextTools
      :floating="props.floating"
      :usage-percent="usagePercent"
      @open="modelOpen = false"
      @search="emit('search')"
    >
      <template #usage="{ onSearch }">
        <UsageDetails
          :runtime-info="runtimeInfo"
          :env-badge-class="envBadgeClass"
          :env-badge-label="envBadgeLabel"
          :env-detail="envDetail"
          @path="openPathPicker"
          @search="onSearch"
        />
      </template>
    </ContextTools>

    <div v-if="session.isBusy" class="sweep"><i /></div>
  </header>
</template>

<style scoped>
.topbar {
  position: relative;
  z-index: 15;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-shrink: 0;
  min-height: 54px;
  padding: calc(var(--safe-top) + 6px) 12px 6px;
  background: color-mix(in srgb, var(--bg) 92%, transparent);
  -webkit-backdrop-filter: blur(14px);
  backdrop-filter: blur(14px);
}
/* 底部柔和融合渐隐（参考 CoomiPlus），消解硬分割线 */
.topbar::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: -18px;
  height: 18px;
  background: linear-gradient(
    to bottom,
    color-mix(in srgb, var(--bg) 80%, transparent),
    transparent
  );
  pointer-events: none;
}

.model-scrim {
  position: fixed;
  inset: 0;
  z-index: 49;
  border: 0;
  background: rgba(15, 23, 42, .26);
}
.model-menu {
  position: fixed;
  z-index: 50;
  top: calc(var(--safe-top) + 54px);
  left: 50%;
  display: flex;
  flex-direction: column;
  width: min(82vw, 316px);
  max-height: min(68vh, 430px);
  overflow: hidden;
  transform: translateX(-50%);
  padding: 6px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg);
  box-shadow: var(--shadow-2);
}
.model-menu-enter-active, .model-menu-leave-active {
  transition: opacity .18s ease, transform .2s cubic-bezier(.22, 1, .36, 1);
}
.model-menu-enter-from, .model-menu-leave-to {
  opacity: 0;
  transform: translateX(-50%) translateY(-6px) scale(.97);
}
.model-scrim-enter-active, .model-scrim-leave-active { transition: opacity .18s ease; }
.model-scrim-enter-from, .model-scrim-leave-to { opacity: 0; }

.model-tabs {
  display: flex;
  flex-wrap: nowrap;
  overflow-x: auto;
  scrollbar-width: none;
  max-width: 100%;
  min-height: 40px;
  border-bottom: 1px solid var(--border);
}
.model-tabs::-webkit-scrollbar { display: none; }
.model-tabs button {
  position: relative;
  flex: 1 0 auto;
  min-width: 0;
  padding: 0 10px;
  color: var(--text-3);
  font-size: 11.5px;
  font-weight: 600;
  white-space: nowrap;
  text-align: center;
}
.model-tabs button.active { color: var(--blue); }
.model-tabs button.active::after {
  content: '';
  position: absolute;
  right: 18%;
  bottom: -1px;
  left: 18%;
  height: 2px;
  border-radius: 2px;
  background: var(--blue);
}
.model-list {
  flex: 1 1 auto;
  min-height: 0;
  max-height: min(44vh, 330px);
  overflow-y: auto;
  padding-top: 5px;
}
.model-list::-webkit-scrollbar-track { margin: 6px 0 12px; }
.model-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 38px;
  padding: 7px 9px;
  border: 0;
  border-radius: var(--r-sm);
  background: none;
  color: var(--text);
  text-align: left;
}
.model-row span { display: flex; flex: 1; min-width: 0; flex-direction: column; overflow: hidden; }
.model-row b { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-family: var(--font-mono); font-size: 12.5px; font-weight: 500; }
.model-row.selected { background: var(--blue-soft); color: var(--blue); }
.model-row:active { background: var(--fill-press); }
.model-empty { padding: 16px 10px; text-align: center; font-size: 12.5px; color: var(--text-3); }
.cap-label { margin: 10px 0 2px 4px; font-size: 11px; font-weight: 700; color: var(--text-3); }
.cap-label:first-child { margin-top: 2px; }

/* 左侧圆形抽屉按钮：与右侧 40px 用量圆环按钮形成对称锚点 */
.icon-btn {
  display: grid;
  place-items: center;
  flex-shrink: 0;
  width: 40px;
  height: 40px;
  border: 1px solid var(--border);
  border-radius: 50%;
  background: var(--fill);
  color: var(--text-2);
  transition: background .15s ease, color .15s ease, transform .12s ease;
}
.icon-btn:active {
  background: var(--fill-press);
  color: var(--blue);
  transform: scale(.94);
}

.center {
  position: relative;
  flex: 1;
  min-width: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 38px;
  padding: 0 10px;
  border: 0;
  border-radius: var(--r-pill);
  background: none;
  color: var(--text);
  transition: background .15s ease;
}
.center:active { background: var(--fill-strong); }
.model {
  font-size: 15px;
  font-weight: 650;
  letter-spacing: -.1px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.plan {
  flex-shrink: 0;
  padding: 2px 7px;
  border-radius: var(--r-pill);
  background: var(--blue-soft);
  color: var(--blue);
  font-size: 11px;
  font-weight: 600;
}
.demo {
  flex-shrink: 0;
  padding: 2px 7px;
  border-radius: var(--r-pill);
  background: var(--orange-soft);
  color: var(--orange);
  font-size: 11px;
  font-weight: 600;
}
.caret { flex-shrink: 0; color: var(--text-3); }

/* 底边扫光：运行态轻提示 */
.sweep {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  height: 2px;
  overflow: hidden;
}
.sweep i {
  display: block;
  width: 100%;
  height: 100%;
  background: linear-gradient(90deg, transparent, var(--blue), transparent);
  animation: coomi-sweep 1.25s ease-in-out infinite;
}
</style>
