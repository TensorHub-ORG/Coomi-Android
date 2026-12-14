<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { useConfigStore, THEME_MODES } from '@/stores/config'
import PageHead from '@/components/PageHead.vue'
import CoomiIcon from '@/components/CoomiIcon.vue'
import { goBack } from '@/bridge/navigation'

const router = useRouter()
const config = useConfigStore()
const mottoFonts = [
  { value: 'default', label: '默认', desc: '简洁的无衬线字体' },
  { value: 'guofeng', label: '国风', desc: '小幅书法艺术字' },
] as const
const customAppearanceEnabled = ref(document.documentElement.dataset.customAppearance === 'true')

function syncCustomAppearance() {
  customAppearanceEnabled.value = document.documentElement.dataset.customAppearance === 'true'
}

onMounted(() => window.addEventListener('coomi:appearance-changed', syncCustomAppearance))
onBeforeUnmount(() => window.removeEventListener('coomi:appearance-changed', syncCustomAppearance))
</script>

<template>
  <div class="page">
    <PageHead title="外观" @back="goBack(router, '/settings')" />
    <main class="body">
      <p class="sec-label">主题</p>
      <div class="group theme-options" :class="{ disabled: customAppearanceEnabled }">
        <button v-for="m in THEME_MODES" :key="m.mode" class="row" :disabled="customAppearanceEnabled" @click="config.setThemeMode(m.mode)">
          <span class="ri" :class="{ on: config.themeMode === m.mode }">
            <CoomiIcon :name="m.mode === 'dark' ? 'moon' : m.mode === 'light' ? 'sun' : 'phone'" :size="17" />
          </span>
          <span class="rt">
            <span class="rmain">{{ m.label }}</span>
            <span class="rsub">{{ m.desc }}</span>
          </span>
          <CoomiIcon v-if="config.themeMode === m.mode" name="check" :size="17" class="tick" />
        </button>
      </div>
      <p v-if="customAppearanceEnabled" class="note">当前由系统或原生外观配置接管主题选择。</p>
      <p class="sec-label motto-label">初始会话界面标语字体</p>
      <div class="group" role="radiogroup" aria-label="初始会话界面标语字体">
        <button v-for="font in mottoFonts" :key="font.value" class="row" role="radio"
          :aria-checked="config.mottoFont === font.value" @click="config.setMottoFont(font.value)">
          <span class="rt"><span class="rmain">{{ font.label }}</span><span class="rsub">{{ font.desc }}</span></span>
          <CoomiIcon v-if="config.mottoFont === font.value" name="check" :size="17" class="tick" />
        </button>
      </div>
      <p class="sec-label motto-label">会话瀑布流样式</p>
      <div class="group">
        <button class="row" role="switch" :aria-checked="config.waterfallCardFrame" @click="config.setWaterfallCardFrame(!config.waterfallCardFrame)">
          <span class="ri" :class="{ on: config.waterfallCardFrame }"><CoomiIcon name="chat" :size="17" /></span>
          <span class="rt">
            <span class="rmain">会话瀑布流卡片底框</span>
            <span class="rsub">{{ config.waterfallCardFrame ? '开启：AI 回复带卡片底框' : '关闭：AI 回复无底框直出' }}</span>
          </span>
          <span class="sw" :class="{ on: config.waterfallCardFrame }" />
        </button>
      </div>
    </main>
  </div>
</template>

<style scoped>
.page { display: flex; flex-direction: column; height: 100%; background: var(--page); }
.body { flex: 1; overflow-y: auto; padding: 14px 12px calc(var(--safe-bottom) + 24px); }
.sec-label { margin: 2px 0 0; }
.motto-label { margin-top: 20px; }
.group { border-radius: var(--r-card); background: var(--bg); box-shadow: var(--shadow-1); overflow: hidden; }
.row { display: flex; align-items: center; gap: 11px; width: 100%; min-height: 56px; padding: 11px 13px; text-align: left; background: var(--bg); }
.row + .row { border-top: 1px solid var(--border); }
.row:active { background: var(--fill); }
.theme-options.disabled { opacity: .42; }
.theme-options .row:disabled { color: inherit; cursor: default; }
.theme-options .row:disabled:active { background: var(--bg); }
.ri { display: grid; place-items: center; flex-shrink: 0; width: 32px; height: 32px; border-radius: 9px; background: var(--fill-strong); color: var(--text-2); }
.ri.on { background: var(--blue-soft); color: var(--blue); }
.rt { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
.rmain { font-size: 14.5px; font-weight: 550; color: var(--text); }
.rsub { font-size: 12.2px; line-height: 1.5; color: var(--text-3); }
.tick { flex-shrink: 0; color: var(--blue); }
.sw {
  position: relative; flex-shrink: 0; width: 42px; height: 24px;
  border-radius: 999px; background: var(--fill-strong);
  transition: background .18s ease;
}
.sw::after {
  content: ''; position: absolute; top: 3px; left: 3px;
  width: 18px; height: 18px; border-radius: 50%;
  background: var(--bg); box-shadow: 0 1px 3px rgba(0, 0, 0, .18);
  transition: transform .18s cubic-bezier(.22, .68, .19, 1);
}
.sw.on { background: var(--blue); }
.sw.on::after { transform: translateX(18px); }
.note { margin: 12px 4px 0; font-size: 12px; line-height: 1.6; color: var(--text-3); }
</style>
