import { onBeforeUnmount, ref, watch, type Ref } from 'vue'

/**
 * 瀑布流跟随滚动。
 *
 * 规则：只有用户自己的触摸/滚轮操作才决定脱离跟随；
 * 虚拟列表重测量或内容长高不会误判为用户上翻；
 * 且单帧内只写一次位置，避免输出时上下闪动。
 */
const DETACH_PX = 12
const REATTACH_PX = 8
const SAME_POS_PX = 2
const INERTIA_MS = 700
const DETACH_COOLDOWN_MS = 400
const SMOOTH_MS = 800

export function useAutoScroll(
  target: Ref<HTMLElement | null>,
  settleVirtualBottom?: () => void,
) {
  const following = ref(true)
  let raf = 0
  let suppressUntil = 0
  let touching = false
  let touchReleaseTimer: ReturnType<typeof setTimeout> | null = null
  let attached: HTMLElement | null = null
  let lastInputTs = 0
  let lastScrollTop = 0
  let touchEndAt = 0
  let detachedAt = 0

  function distanceFromBottom(el: HTMLElement): number {
    return el.scrollHeight - el.scrollTop - el.clientHeight
  }

  function detach() {
    if (!following.value) return
    following.value = false
    detachedAt = performance.now()
  }

  function onScroll() {
    const el = target.value
    if (!el) return
    const now = performance.now()
    const top = el.scrollTop
    const movedUp = top < lastScrollTop - 4
    lastScrollTop = top
    const d = distanceFromBottom(el)

    if (!following.value) {
      if (d < REATTACH_PX && now - detachedAt > DETACH_COOLDOWN_MS && now >= suppressUntil) {
        following.value = true
      }
      return
    }

    if (now < suppressUntil) return
    const touchingNow = touching || now - touchEndAt < INERTIA_MS
    const recentWheel = now - lastInputTs < 250
    if (d > DETACH_PX && movedUp && (touchingNow || recentWheel)) {
      detach()
      return
    }
    if (d > DETACH_PX && touching) detach()
  }

  /** 内容变化后调用；只在跟随态生效。 */
  function follow() {
    if (!following.value || touching) return
    if (raf) return
    raf = requestAnimationFrame(() => {
      raf = 0
      const scroller = target.value
      if (!scroller || !following.value || touching) return
      const bottom = scroller.scrollHeight
      if (settleVirtualBottom) {
        settleVirtualBottom()
      } else if (Math.abs(scroller.scrollTop - (bottom - scroller.clientHeight)) > SAME_POS_PX) {
        scroller.scrollTop = bottom
      }
      lastScrollTop = scroller.scrollTop
    })
  }

  /** 无条件回到底部（进入会话 / 切换会话 / 点击“回到底部”）。 */
  function jumpToBottom() {
    const el = target.value
    if (!el) return
    following.value = true
    touching = false
    suppressUntil = performance.now() + SMOOTH_MS
    el.scrollTop = el.scrollHeight
    settleVirtualBottom?.()
    lastScrollTop = el.scrollTop
  }

  function onTouchStart() {
    touching = true
    touchEndAt = 0
    if (touchReleaseTimer) { clearTimeout(touchReleaseTimer); touchReleaseTimer = null }
    const el = target.value
    if (el) lastScrollTop = el.scrollTop
    lastInputTs = performance.now()
  }

  function onTouchMove() {
    lastInputTs = performance.now()
  }

  function onTouchEnd() {
    touching = false
    touchEndAt = performance.now()
    if (touchReleaseTimer) clearTimeout(touchReleaseTimer)
    touchReleaseTimer = setTimeout(() => {
      touchReleaseTimer = null
      const el = target.value
      if (!el) return
      if (!following.value && distanceFromBottom(el) < REATTACH_PX
        && performance.now() - detachedAt > DETACH_COOLDOWN_MS) {
        following.value = true
      }
    }, 120)
  }

  function markUserInput() {
    lastInputTs = performance.now()
    const el = target.value
    if (el) lastScrollTop = el.scrollTop
  }

  function detachListeners(el: HTMLElement | null) {
    if (!el) return
    el.removeEventListener('scroll', onScroll)
    el.removeEventListener('touchstart', onTouchStart)
    el.removeEventListener('touchmove', onTouchMove)
    el.removeEventListener('touchend', onTouchEnd)
    el.removeEventListener('touchcancel', onTouchEnd)
    el.removeEventListener('wheel', markUserInput)
    el.removeEventListener('pointerdown', markUserInput)
  }

  function attach(el: HTMLElement | null) {
    if (attached === el) return
    detachListeners(attached)
    attached = el
    if (!el) return
    lastScrollTop = el.scrollTop
    el.addEventListener('scroll', onScroll, { passive: true })
    el.addEventListener('touchstart', onTouchStart, { passive: true })
    el.addEventListener('touchmove', onTouchMove, { passive: true })
    el.addEventListener('touchend', onTouchEnd, { passive: true })
    el.addEventListener('touchcancel', onTouchEnd, { passive: true })
    el.addEventListener('wheel', markUserInput, { passive: true })
    el.addEventListener('pointerdown', markUserInput, { passive: true })
    follow()
  }

  watch(target, attach, { immediate: true })

  onBeforeUnmount(() => {
    detachListeners(attached)
    attached = null
    if (raf) cancelAnimationFrame(raf)
    if (touchReleaseTimer) clearTimeout(touchReleaseTimer)
  })

  return { following, follow, jumpToBottom }
}
