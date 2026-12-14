<script setup lang="ts">
/**
 * 对话内嵌 HTML 实时预览框（show_html）。
 *
 * 安全边界：
 * 1) iframe sandbox 仅授予 `allow-scripts`，严禁 `allow-same-origin`，
 *    确保隔离在唯一不透明源中，无法访问宿主 DOM、Cookie、localStorage 或同源接口；
 * 2) 不授予 `allow-top-navigation` / `allow-popups`；
 * 3) 通过 srcdoc 注入严格 CSP（仅允许 https / data / blob 资源），拦截明文请求。
 */
import { computed, ref } from 'vue'
import CoomiIcon from '@/components/CoomiIcon.vue'

interface Props {
  title: string
  html: string
  height?: number
}
const props = withDefaults(defineProps<Props>(), { height: 420 })

const expanded = ref(false)
const reloadKey = ref(0)
const frameHeight = computed(() => (expanded.value ? Math.max(props.height, 560) : props.height))

const srcdoc = computed(() => {
  const guard = [
    '<meta charset="utf-8">',
    '<meta name="viewport" content="width=device-width, initial-scale=1">',
    `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src https: data: blob:; style-src 'unsafe-inline' https:; script-src 'unsafe-inline' https:; font-src https: data:; connect-src https:;">`,
  ].join('')
  const html = props.html
  if (/<head[^>]*>/i.test(html)) {
    return html.replace(/<head([^>]*)>/i, match => match + guard)
  }
  if (/<html[^>]*>/i.test(html)) {
    return html.replace(/<html([^>]*)>/i, match => `${match}<head>${guard}</head>`)
  }
  return `<!doctype html><html><head>${guard}</head><body>${html}</body></html>`
})

function reload() {
  reloadKey.value += 1
}
</script>

<template>
  <section class="html-card" @click.stop>
    <header class="html-head">
      <span class="html-badge">HTML</span>
      <span class="html-title" :title="title">{{ title || 'HTML 预览' }}</span>
      <button class="html-btn" type="button" :aria-label="expanded ? '收起' : '展开'" @click="expanded = !expanded">
        <CoomiIcon :name="expanded ? 'chevronUp' : 'chevronDown'" :size="15" />
        <span>{{ expanded ? '收起' : '展开' }}</span>
      </button>
      <button class="html-btn" type="button" aria-label="重新运行" @click="reload">
        <CoomiIcon name="refresh" :size="15" />
      </button>
    </header>
    <iframe
      :key="reloadKey"
      class="html-frame"
      :style="{ height: frameHeight + 'px' }"
      :srcdoc="srcdoc"
      :title="title || 'HTML 预览'"
      sandbox="allow-scripts"
      referrerpolicy="no-referrer"
      loading="lazy"
    />
    <p class="html-note">预览在隔离沙箱中运行，无法访问应用数据</p>
  </section>
</template>

<style scoped>
.html-card {
  margin: 0 9px 9px;
  border: 1px solid var(--border);
  border-radius: var(--r-md);
  background: var(--bg);
  overflow: hidden;
}
.html-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--fill);
}
.html-badge {
  flex: none;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--blue-soft);
  color: var(--blue);
  font-size: 10.5px;
  font-weight: 650;
  letter-spacing: .2px;
}
.html-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text);
  font-size: 12.5px;
  font-weight: 550;
}
.html-btn {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  flex: none;
  padding: 4px 8px;
  border-radius: var(--r-sm);
  background: transparent;
  color: var(--text-2);
  font-size: 12px;
}
.html-btn:active { background: var(--fill-press); }
.html-frame {
  display: block;
  width: 100%;
  border: 0;
  background: #fff;
}
.html-note {
  padding: 5px 10px 6px;
  color: var(--text-3);
  font-size: 11px;
}
</style>
