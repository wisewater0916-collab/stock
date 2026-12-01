<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, type Status } from '../api'
import { refreshSession } from '../session'
import { num, time, usd } from '../format'
import NavChart from '../components/NavChart.vue'
import TotpInput from '../components/TotpInput.vue'

// 화면에서 풀 수 있는 정지 사유 (백엔드 PaperController.MANUALLY_CLEARABLE과 같음)
const CLEARABLE = ['EXTERNAL_ORDER', 'DRAWDOWN_HALT', 'PRE_OPEN_MISSED']
const HALT_TEXT: Record<string, string> = {
  EXTERNAL_ORDER: '앱 밖에서 낸 주문이 감지됨. 증권사에서 확인 후 해제',
  DRAWDOWN_HALT: '고점 대비 손실 한도 도달. 원인 검토 후 해제',
  PRE_OPEN_MISSED: '개장 전 작업을 놓침. 보유 보호 상태 확인 후 해제',
  PRIOR_DAY_LOSS: '전일 손실 한도. 다음 세션에 자동 해제',
  PROTECTION_DEGRADED: '보호 주문 부족. 보호가 복구되면 자동 해제',
  UNRESOLVED_ORDER: '상태 불명 주문. 대사가 끝나면 자동 해제',
  RECONCILIATION_MISMATCH: '대사 불일치. 일치하면 자동 해제',
}

const router = useRouter()
const status = ref<Status | null>(null)
const error = ref('')
const message = ref('')
const clearing = ref<string | null>(null)
const revoking = ref(false)
const code = ref('')
const busy = ref(false)

const equity = computed(() => (status.value?.nav.length ? status.value.nav[0].nav : null))

async function load() {
  error.value = ''
  try {
    status.value = await api.get<Status>('/api/paper/status')
  } catch (e) {
    error.value = (e as Error).message
  }
}

function startClear(reason: string) {
  clearing.value = reason
  revoking.value = false
  code.value = ''
  message.value = ''
}

async function clearHalt() {
  if (!clearing.value) return
  busy.value = true
  error.value = ''
  try {
    await api.post(`/api/paper/halts/${encodeURIComponent(clearing.value)}/clear`, { totp: code.value })
    message.value = `${clearing.value} 정지를 해제했습니다.`
    clearing.value = null
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    code.value = ''
    busy.value = false
  }
}

async function revokeAll() {
  busy.value = true
  error.value = ''
  try {
    await api.post('/api/auth/revoke-sessions', { code: code.value })
    await refreshSession()
    router.replace('/login')
  } catch (e) {
    error.value = (e as Error).message
    code.value = ''
  } finally {
    busy.value = false
  }
}

onMounted(load)
</script>

<template>
  <h1>대시보드</h1>
  <div v-if="error" class="error">{{ error }}</div>
  <div v-if="message" class="success">{{ message }}</div>
  <template v-if="status">
    <div class="grid">
      <div class="card stat">
        <div class="label">계좌</div>
        <div class="value">{{ status.account.accountId }}</div>
        <div class="muted">{{ status.account.controlState }} · {{ status.account.exitTier }}</div>
      </div>
      <div class="card stat">
        <div class="label">현금</div>
        <div class="value">{{ usd(status.cash) }}</div>
      </div>
      <div class="card stat">
        <div class="label">최근 NAV</div>
        <div class="value">{{ usd(equity) }}</div>
        <div class="muted">{{ status.nav[0]?.session_date ?? '아직 없음' }}</div>
      </div>
      <div class="card stat">
        <div class="label">신규 진입</div>
        <div class="value">
          <span v-if="status.account.entryHalted" class="badge danger">정지</span>
          <span v-else class="badge ok">허용</span>
        </div>
      </div>
    </div>

    <div v-if="status.halts.length" class="card">
      <h2>정지 사유</h2>
      <div class="table-wrap">
        <table>
          <thead><tr><th>사유</th><th>설명</th><th>건 주체</th><th>시작</th><th></th></tr></thead>
          <tbody>
            <tr v-for="h in status.halts" :key="h.reason">
              <td><code>{{ h.reason }}</code></td>
              <td>{{ HALT_TEXT[h.reason] ?? '' }}</td>
              <td>{{ h.actor }}</td>
              <td>{{ time(h.since) }}</td>
              <td>
                <button v-if="CLEARABLE.includes(h.reason)" @click="startClear(h.reason)">해제</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="clearing" class="notice">
        <p><code>{{ clearing }}</code> 정지를 해제하려면 인증 앱 코드를 넣으세요. 해제 기록이 감사 로그에 남습니다.</p>
        <div class="row">
          <TotpInput v-model="code" :disabled="busy" autofocus @submit="clearHalt" />
          <button class="primary" :disabled="busy || code.length !== 6" @click="clearHalt">해제</button>
          <button :disabled="busy" @click="clearing = null">취소</button>
        </div>
      </div>
    </div>

    <div class="card">
      <h2>NAV (최근 30세션)</h2>
      <NavChart v-if="status.nav.length" :rows="status.nav" />
      <p v-else class="muted">아직 NAV 기록이 없습니다. 첫 마감 작업 뒤에 생깁니다.</p>
    </div>

    <div class="card">
      <h2>보유 종목</h2>
      <div class="table-wrap">
        <table v-if="status.positions.length">
          <thead>
            <tr><th>종목</th><th class="num">수량</th><th class="num">평균단가</th><th class="num">보호 stop</th><th>진입 세션</th><th>청산 요청</th></tr>
          </thead>
          <tbody>
            <tr v-for="p in status.positions" :key="p.symbol">
              <td>{{ p.symbol }}</td>
              <td class="num">{{ num(p.quantity, 0) }}</td>
              <td class="num">{{ usd(p.avgCost) }}</td>
              <td class="num">{{ usd(p.stopPrice) }}</td>
              <td>{{ p.openedSession ?? '-' }}</td>
              <td>{{ p.exitRequestedSession ?? '-' }}</td>
            </tr>
          </tbody>
        </table>
        <p v-else class="muted">보유 종목이 없습니다.</p>
      </div>
    </div>

    <div class="card">
      <h2>최근 작업</h2>
      <div class="table-wrap">
        <table v-if="status.jobs.length">
          <thead><tr><th>작업</th><th>키</th><th>상태</th><th class="num">시도</th><th>시작</th><th>오류</th></tr></thead>
          <tbody>
            <tr v-for="j in status.jobs" :key="j.run_key">
              <td>{{ j.job_name }}</td>
              <td class="mono">{{ j.run_key }}</td>
              <td>
                <span class="badge" :class="j.status === 'SUCCEEDED' ? 'ok' : j.status === 'FAILED' || j.status === 'DEAD_LETTER' ? 'danger' : 'warn'">{{ j.status }}</span>
              </td>
              <td class="num">{{ j.attempts }}</td>
              <td>{{ time(j.started_at) }}</td>
              <td class="muted">{{ j.error ?? '' }}</td>
            </tr>
          </tbody>
        </table>
        <p v-else class="muted">아직 작업 기록이 없습니다.</p>
      </div>
    </div>
  </template>

  <div class="card">
    <h2>보안</h2>
    <p class="muted">기기를 잃어버렸거나 의심스러운 접속이 있으면 이 계정의 모든 세션(지금 이 화면 포함)을 끝냅니다.</p>
    <div v-if="revoking" class="row">
      <TotpInput v-model="code" :disabled="busy" autofocus @submit="revokeAll" />
      <button class="danger" :disabled="busy || code.length !== 6" @click="revokeAll">모든 세션 종료</button>
      <button :disabled="busy" @click="revoking = false">취소</button>
    </div>
    <button v-else class="danger" @click="revoking = true; clearing = null; code = ''">모든 세션 종료…</button>
  </div>
</template>
