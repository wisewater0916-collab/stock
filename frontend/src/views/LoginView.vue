<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { api } from '../api'
import { refreshSession, session } from '../session'
import TotpInput from '../components/TotpInput.vue'

const router = useRouter()
const username = ref('')
const password = ref('')
const code = ref('')
const step = ref<'password' | 'totp'>(session.totpPending ? 'totp' : 'password')
const error = ref('')
const busy = ref(false)

async function submitPassword() {
  error.value = ''
  busy.value = true
  try {
    await api.post('/api/auth/login', { username: username.value, password: password.value })
    password.value = ''
    step.value = 'totp'
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

async function submitCode() {
  error.value = ''
  busy.value = true
  try {
    await api.post('/api/auth/totp', { code: code.value })
    await refreshSession()
    router.replace('/')
  } catch (e) {
    error.value = (e as Error).message
    code.value = ''
    await refreshSession()
    if (!session.totpPending) step.value = 'password'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="card narrow">
    <h1>로그인</h1>
    <form v-if="step === 'password'" @submit.prevent="submitPassword">
      <label for="u">사용자 이름</label>
      <input id="u" v-model="username" autocomplete="username" required />
      <label for="p">비밀번호</label>
      <input id="p" v-model="password" type="password" autocomplete="current-password" required />
      <div v-if="error" class="error">{{ error }}</div>
      <p><button class="primary" :disabled="busy">다음</button></p>
      <p class="muted">5번 틀리면 15분 동안 잠깁니다.</p>
    </form>
    <div v-else>
      <p>인증 앱의 6자리 코드를 넣으세요. 5분 안에 넣어야 합니다.</p>
      <div class="row">
        <TotpInput v-model="code" :disabled="busy" autofocus @submit="submitCode" />
        <button class="primary" :disabled="busy || code.length !== 6" @click="submitCode">로그인</button>
      </div>
      <div v-if="error" class="error">{{ error }}</div>
    </div>
  </div>
</template>
