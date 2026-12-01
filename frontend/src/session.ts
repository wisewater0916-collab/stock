import { reactive } from 'vue'
import { api, type AuthState } from './api'

export const session = reactive<AuthState & { loaded: boolean }>({
  loaded: false,
  setupRequired: false,
  authenticated: false,
  username: null,
  totpPending: false,
})

export async function refreshSession(): Promise<void> {
  const s = await api.get<AuthState>('/api/auth/state')
  Object.assign(session, s, { loaded: true })
}
