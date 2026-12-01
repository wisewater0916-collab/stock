<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import QRCode from 'qrcode'
import { api } from '../api'
import { refreshSession } from '../session'
import TotpInput from '../components/TotpInput.vue'

const router = useRouter()
const setupToken = ref('')
const username = ref('')
const password = ref('')
const password2 = ref('')
const secret = ref('')
const qr = ref('')
const code = ref('')
const error = ref('')
const busy = ref(false)

async function start() {
  error.value = ''
  if (password.value !== password2.value) {
    error.value = '비밀번호가 서로 다릅니다.'
    return
  }
  busy.value = true
  try {
    const r = await api.post<{ secret: string; otpauthUri: string }>('/api/auth/setup', {
      setupToken: setupToken.value,
      username: username.value,
      password: password.value,
    })
    secret.value = r.secret
    qr.value = await QRCode.toDataURL(r.otpauthUri, { margin: 1, width: 220 })
    password.value = password2.value = setupToken.value = ''
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

async function confirm() {
  error.value = ''
  busy.value = true
  try {
    await api.post('/api/auth/setup/confirm', { code: code.value })
    secret.value = ''
    await refreshSession()
    router.replace('/')
  } catch (e) {
    error.value = (e as Error).message
    code.value = ''
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="card narrow">
    <h1>운영자 계정 만들기</h1>
    <template v-if="!secret">
      <p class="muted">처음 한 번만 합니다. 설정 토큰은 서버 <code>.env</code>의 <code>TRADING_SETUP_TOKEN</code> 값입니다.</p>
      <form @submit.prevent="start">
        <label for="tok">설정 토큰</label>
        <input id="tok" v-model="setupToken" type="password" autocomplete="off" required />
        <label for="u">사용자 이름</label>
        <input id="u" v-model="username" autocomplete="username" pattern="[A-Za-z0-9._\-]{3,32}" required />
        <label for="p">비밀번호 (12자 이상)</label>
        <input id="p" v-model="password" type="password" autocomplete="new-password" minlength="12" required />
        <label for="p2">비밀번호 확인</label>
        <input id="p2" v-model="password2" type="password" autocomplete="new-password" minlength="12" required />
        <div v-if="error" class="error">{{ error }}</div>
        <p><button class="primary" :disabled="busy">다음</button></p>
      </form>
    </template>
    <template v-else>
      <p>인증 앱(Google Authenticator, 1Password 등)으로 QR을 찍은 뒤, 앱에 나온 6자리 코드를 넣으세요.</p>
      <div class="qr"><img :src="qr" alt="TOTP 등록 QR 코드" width="220" height="220" /></div>
      <p class="muted">QR을 못 찍으면 이 키를 직접 입력: <code>{{ secret }}</code></p>
      <label for="c">6자리 코드</label>
      <div class="row">
        <TotpInput id="c" v-model="code" :disabled="busy" autofocus @submit="confirm" />
        <button class="primary" :disabled="busy || code.length !== 6" @click="confirm">등록 완료</button>
      </div>
      <div v-if="error" class="error">{{ error }}</div>
    </template>
  </div>
</template>
