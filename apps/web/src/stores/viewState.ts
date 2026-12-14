import { ref } from 'vue'

export type SettingsTabId = 'chat' | 'capabilities' | 'runtime' | 'app'

export const settingsTab = ref<SettingsTabId>('chat')
export const settingsScroll = new Map<string, number>()
export const chatScroll = new Map<string, { top: number; following: boolean }>()
