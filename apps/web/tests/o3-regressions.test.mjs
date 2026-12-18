import assert from 'node:assert/strict'
import test from 'node:test'
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = new URL('../', import.meta.url)
const read = (file) => readFileSync(new URL(file, root), 'utf8')
const catalog = JSON.parse(read('src/utils/modelPriceCatalog.json'))
function listVueFiles(dir) {
 const out = []
 for (const entry of readdirSync(dir)) {
  const full = join(dir, entry)
  if (statSync(full).isDirectory()) out.push(...listVueFiles(full))
  else if (full.endsWith('.vue')) out.push(full)
 }
 return out
}
test('unknown prices have no invented fallback; cached tokens bounded', () => {
 const source = read('src/utils/modelPrices.ts')
 assert(!source.includes('DEFAULT_PRICE'))
 assert(source.includes('Math.min(i,cached)'))
 assert(Object.keys(catalog).length > 200)
 for(const item of Object.values(catalog)) {assert(Number.isFinite(item.in));assert(Number.isFinite(item.out));assert(item.source.startsWith('models.dev/'))}
})
test('balance toggle opens visible currency-preserving panel', () => {
 const top=read('src/components/BillingDetails.vue')
 assert(top.includes('class="billing-details"'))
 assert(top.includes('provider_id=${encodeURIComponent(provider)}'))
 assert(top.includes('item.currency'))
 assert(!top.includes('amount * 7.2'))
 assert(top.includes('record.input_tokens,record.output_tokens,record.cached_input_tokens'))
})
test('DeepTrace injection removed; permission default synced before commands', () => {
 const html=read('index.html'), session=read('src/stores/session.ts')
 assert(!html.includes('deeptrace')); assert(!html.includes('coomi-patch'))
 assert(session.includes('await config.syncStartupPermission()'))
})

test('global animation off disables UI switch and remains reversible',()=>{
 const app=read('src/App.vue'),config=read('src/stores/config.ts'),settings=read('src/views/SettingsView.vue')
 assert(app.includes('getChildren(true, true, true)'))
 assert(!app.includes('globalTimeline?.kill()'))
 assert(!app.includes(':css="!config.allAnimationsOff"'))
 assert(config.includes("sendMorphAnimation.value = false"))
 assert(settings.includes(':disabled="config.allAnimationsOff"'))
 assert(read('src/composables/useGsap.ts').includes('allAnimationsOff'))
})

test('scoped CSS never combines :global(...) with descendant selectors (prevents root white-screen truncation)', () => {
 const srcRoot = fileURLToPath(new URL('src', root))
 const badFiles = []
 for (const file of listVueFiles(srcRoot)) {
  const source = readFileSync(file, 'utf8')
  for (const match of source.matchAll(/<style\b[^>]*\bscoped\b[^>]*>([\s\S]*?)<\/style>/g)) {
   const css = match[1].replace(/\/\*[\s\S]*?\*\//g, '')
   if (/:global\([^)]*\)\s+[.#a-zA-Z[*]/.test(css)) {
    badFiles.push(file)
   }
  }
 }
 assert.deepEqual(badFiles, [], `Scoped :global(...) followed by descendant selector truncates in Vue SFC compiler: ${badFiles.join(', ')}`)
 const slider = read('src/components/ReasoningEffortSlider.vue')
 assert(slider.includes(':root[data-all-animations-off] .rail-shimmer'))
 assert(!slider.includes(':global([data-all-animations-off])'))
})
