import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import {
  MAX_TRANSCRIPT_ITEMS,
  buildTimelineBlocks,
  parseTranscript,
  transcriptTail,
} from '../src/utils/chatTimeline.ts'
import type { Timelineitem, ToolCard } from '../src/stores/viewModel.ts'

function tool(callId: string, images?: string[]): ToolCard {
  return {
    kind: 'tool',
    callId,
    toolName: 'show_image',
    arguments: { path: `/tmp/${callId}.png` },
    status: 'success',
    images,
  }
}

test('groups consecutive tool cards without losing stable timeline keys', () => {
  const items: Timelineitem[] = [
    { kind: 'user', id: 'u1', content: 'start' },
    tool('t1'),
    tool('t2'),
    { kind: 'assistant', id: 'a1', content: 'done', streaming: false },
    tool('t3'),
  ]

  const blocks = buildTimelineBlocks(items)
  assert.deepEqual(blocks.map(block => block.key), ['user:u1', 'g:t1', 'assistant:a1', 'g:t3'])
  assert.equal(blocks[1].t, 'tools')
  assert.deepEqual(blocks[1].t === 'tools' ? blocks[1].cards.map(card => card.callId) : [], ['t1', 't2'])
  assert.equal(blocks[3].t === 'tools' ? blocks[3].cards[0] : null, items[4])
})

test('builds a 5,000-item variable-height timeline without truncating content', () => {
  const longMarkdown = `${'# Long response\n\n'}${'| cell | value |\n|---|---|\n'.repeat(2_000)}END_MARKER`
  const image = 'data:image/png;base64,iVBORw0KGgo='
  const items: Timelineitem[] = Array.from({ length: 4_997 }, (_, index) => index % 2 === 0
    ? { kind: 'user', id: `m${index}`, content: `message ${index}` }
    : { kind: 'assistant', id: `m${index}`, content: `message ${index}`, streaming: false })
  items.push({ kind: 'assistant', id: 'long', content: longMarkdown, streaming: false })
  items.push(tool('image-1', [image]))
  items.push(tool('image-2', [image]))

  const blocks = buildTimelineBlocks(items)
  assert.equal(items.length, 5_000)
  assert.equal(blocks.length, 4_999)
  const markdownBlock = blocks[4_997]
  assert.equal(
    markdownBlock.t === 'one' && markdownBlock.item.kind === 'assistant'
      ? markdownBlock.item.content
      : '',
    longMarkdown,
  )
  const finalBlock = blocks.at(-1)
  assert.deepEqual(
    finalBlock?.t === 'tools' ? finalBlock.cards.flatMap(card => card.images ?? []) : [],
    [image, image],
  )
})

test('session fallback persistence keeps the newest bounded transcript intact', () => {
  const items: Timelineitem[] = Array.from({ length: 1_200 }, (_, index) => ({
    kind: 'assistant',
    id: `a${index}`,
    content: index === 1_199 ? `${'large markdown\n'.repeat(3_000)}LAST` : `message ${index}`,
    streaming: false,
  }))

  const tail = transcriptTail(items)
  assert.equal(tail.length, MAX_TRANSCRIPT_ITEMS)
  assert.equal('id' in tail[0] ? tail[0].id : '', 'a800')
  const last = tail.at(-1)
  assert.match(last?.kind === 'assistant' ? last.content : '', /LAST$/)
  assert.deepEqual(parseTranscript(JSON.stringify(tail)), tail)
  assert.deepEqual(parseTranscript('{broken'), [])
  assert.deepEqual(transcriptTail(items, 0), [])
})

test('transient send morph state is never restored from persistence', () => {
  const items: Timelineitem[] = [{ kind: 'user', id: 'u1', mid: '', content: 'hello', morphing: true, morphArrived: true }]
  const saved = transcriptTail(items)
  assert.deepEqual(saved, [{ kind: 'user', id: 'u1', mid: '', content: 'hello' }])
  assert.deepEqual(parseTranscript(JSON.stringify(items)), [
    { kind: 'user', id: 'u1', mid: '', content: 'hello', morphing: false, morphArrived: false },
  ])
})

test('chat templates retain dynamic measurement and lazy image contracts', async () => {
  const chat = await readFile(new URL('../src/views/ChatView.vue', import.meta.url), 'utf8')
  const toolCard = await readFile(new URL('../src/components/ToolCardItem.vue', import.meta.url), 'utf8')
  const fileInline = await readFile(new URL('../src/components/FileInline.vue', import.meta.url), 'utf8')

  assert.match(chat, /<DynamicScroller\b/)
  assert.match(chat, /<DynamicScrollerItem\b/)
  assert.match(chat, /key-field="key"/)
  assert.match(chat, /:size-dependencies=/)
  assert.match(chat, /ResizeObserver/)
  assert.match(toolCard, /loading="lazy"\s+decoding="async"/)
  assert.match(fileInline, /loading="lazy"\s+decoding="async"/)
})


test('turn processes preserve final answers, pending approvals, attachments and stable references', () => {
  const items: Timelineitem[] = [
    { kind:'user',id:'u',mid:'u',content:'task',turnId:'u',attachments:[{name:'a',path:'/a',size:1,mimeType:'text/plain'}] },
    { kind:'reasoning',id:'r',content:'thought',expanded:false,streaming:true,turnId:'u' },
    { ...tool('t'),turnId:'u' },
    { kind:'assistant',id:'middle',mid:'m',content:'working',streaming:false,turnId:'u' },
    { ...tool('approval'),status:'awaiting_approval',turnId:'u' },
    { kind:'question',callId:'q',questions:[],answered:false,turnId:'u' },
    { kind:'assistant',id:'final',mid:'f',content:'answer',streaming:false,turnId:'u' },
  ]
  const live = buildTimelineBlocks(items, true)
  assert.deepEqual(live.map(b=>b.t), ['one','process','tools','one','one'])
  assert.equal(live[1].t === 'process' && live[1].running, true)
  assert.equal(buildTimelineBlocks(items, true), live)
  assert.equal(live.at(-1)?.t === 'one' && live.at(-1).item.content, 'answer')
  const done = buildTimelineBlocks(items)
  assert.equal(done[1].t === 'process' && done[1].running, false)
  assert.equal(done[0], live[0])
  assert.equal(items[0].attachments?.[0].name, 'a')
})

test('distinct turn IDs cannot collapse tools across task boundaries', () => {
  const blocks = buildTimelineBlocks([{...tool('a'),turnId:'one'},{...tool('b'),turnId:'two'}])
  assert.equal(blocks.length, 2)
  assert.notEqual(blocks[0].key, blocks[1].key)
})

test('blank or whitespace-only assistant and reasoning cards never split process blocks or hijack final answers', () => {
  const items: Timelineitem[] = [
    { kind: 'user', id: 'u1', mid: 'u1', content: 'analyze image', turnId: 'u1' },
    { kind: 'reasoning', id: 'r1', content: 'We need to inspect', expanded: false, streaming: false, turnId: 'u1' },
    { kind: 'assistant', id: 'blank1', mid: '', content: '', streaming: false, turnId: 'u1' },
    { kind: 'assistant', id: 'ws1', mid: 'm1', content: '  \n\t ', streaming: false, turnId: 'u1' },
    { ...tool('t1'), turnId: 'u1' },
    { kind: 'reasoning', id: 'r_empty', content: '   ', expanded: false, streaming: false, turnId: 'u1' },
    { kind: 'reasoning', id: 'r2', content: 'Now summarizing', expanded: false, streaming: true, turnId: 'u1' },
    { kind: 'assistant', id: 'stream_blank', mid: '', content: '', streaming: true, turnId: 'u1' },
  ]
  const live = buildTimelineBlocks(items, true)
  assert.deepEqual(live.map(b => b.t), ['one', 'process'])
  assert.equal(live[1].t === 'process' ? live[1].blocks.length : 0, 3)

  // Once a real answer arrives, only the non-empty assistant becomes the final answer
  const withAnswer: Timelineitem[] = [
    ...items,
    { kind: 'assistant', id: 'final', mid: 'f1', content: 'Here is the result.', streaming: false, turnId: 'u1' },
    { kind: 'assistant', id: 'trailing_blank', mid: '', content: ' \n ', streaming: false, turnId: 'u1' },
  ]
  const done = buildTimelineBlocks(withAnswer, false)
  assert.deepEqual(done.map(b => b.t), ['one', 'process', 'one'])
  assert.equal(done[2].t === 'one' && done[2].item.kind === 'assistant' ? done[2].item.content : '', 'Here is the result.')
})

test('intermediate assistant narration followed by more tools stays inside one unified process block', () => {
  const items: Timelineitem[] = [
    { kind: 'user', id: 'u1', mid: 'u1', content: 'search hot news', turnId: 'u1' },
    { kind: 'reasoning', id: 'r1', content: 'Stage 1', expanded: false, streaming: false, turnId: 'u1' },
    { kind: 'assistant', id: 'a1', mid: 'a1', content: 'Searching now...', streaming: false, turnId: 'u1' },
    { ...tool('t1'), turnId: 'u1' },
    { kind: 'reasoning', id: 'r2', content: 'Stage 2', expanded: false, streaming: false, turnId: 'u1' },
    { kind: 'assistant', id: 'a2', mid: 'a2', content: 'Broad results, fetching directly...', streaming: false, turnId: 'u1' },
    { ...tool('t2'), status: 'running', turnId: 'u1' },
  ]
  const live = buildTimelineBlocks(items, true)
  assert.deepEqual(live.map(b => b.t), ['one', 'process'])
  assert.equal(live[1].t === 'process' ? live[1].blocks.length : 0, 6)
})

test('MessageBubble hides actions in process/executing turns, adapts selection, and toggles card frame', async () => {
  const bubble = await readFile(new URL('../src/components/MessageBubble.vue', import.meta.url), 'utf8')
  const css = await readFile(new URL('../src/styles/global.css', import.meta.url), 'utf8')
  assert.match(bubble, /v-else-if="hasAssistantContent"/)
  assert.match(bubble, /v-if="showAssistantActions"/)
  assert.match(bubble, /!props\.inProcess/)
  assert.match(bubble, /!isExecutingTurn\.value/)
  assert.match(bubble, /'response-card': showCardFrame, 'response-flat': !showCardFrame/)
  assert.match(bubble, /\.bubble::selection/)
  assert.match(bubble, /--user-selection-bg/)
  assert.match(bubble, /--user-selection-text/)
  // All 11 themes (root light + 10 explicit data-theme blocks) must define user selection tokens
  assert.equal((css.match(/--user-selection-bg:/g) ?? []).length, 11)
  assert.equal((css.match(/--user-selection-text:/g) ?? []).length, 11)
})
