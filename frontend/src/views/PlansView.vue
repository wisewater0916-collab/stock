<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type PlanItemRow, type PlanRow } from '../api'
import { num, shortHash, time, usd } from '../format'
import TotpInput from '../components/TotpInput.vue'

const plans = ref<PlanRow[]>([])
const selected = ref<PlanRow | null>(null)
const items = ref<PlanItemRow[]>([])
const code = ref('')
const error = ref('')
const message = ref('')
const busy = ref(false)
const showRaw = ref(false)

const now = ref(Date.now())
const expired = computed(() => !!selected.value && new Date(selected.value.expires_at).getTime() <= now.value)
const canApprove = computed(() => selected.value?.status === 'READY' && !expired.value)

async function load() {
  error.value = ''
  try {
    plans.value = await api.get<PlanRow[]>('/api/paper/plans')
    if (selected.value) {
      const again = plans.value.find((p) => p.plan_id === selected.value!.plan_id)
      if (again) await select(again)
    } else {
      const ready = plans.value.find((p) => p.status === 'READY')
      if (ready) await select(ready)
    }
  } catch (e) {
    error.value = (e as Error).message
  }
}

async function select(p: PlanRow) {
  selected.value = p
  code.value = ''
  showRaw.value = false
  now.value = Date.now()
  items.value = await api.get<PlanItemRow[]>(`/api/paper/plans/${p.plan_id}/items`)
}

function evidence(e: string): string {
  try {
    const o = JSON.parse(e) as Record<string, string>
    return Object.entries(o).map(([k, v]) => `${k}=${v}`).join(', ')
  } catch {
    return e
  }
}

/** TOTP 재인증 → 승인 nonce(5분, 1회용) → 화면에 보인 해시와 nonce로 승인. */
async function approve() {
  const p = selected.value
  if (!p) return
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    const { nonce } = await api.post<{ nonce: string }>(`/api/paper/plans/${p.plan_id}/approval-nonce`, {
      contentHash: p.content_hash,
      totp: code.value,
    })
    await api.post(`/api/paper/plans/${p.plan_id}/approve`, { contentHash: p.content_hash, nonce })
    message.value = `${p.target_session} 계획 r${p.revision}을 승인했습니다. 개장 전 작업이 예약·제출합니다.`
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    code.value = ''
    busy.value = false
  }
}

async function reject() {
  const p = selected.value
  if (!p) return
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    await api.post(`/api/paper/plans/${p.plan_id}/reject`)
    message.value = `${p.target_session} 계획 r${p.revision}을 거절했습니다. 이 세션에는 이 계획의 주문을 내지 않습니다.`
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

function badge(s: string) {
  return s === 'READY' ? 'warn' : s === 'APPROVED' || s === 'RESERVED' ? 'ok' : s === 'REJECTED' ? 'danger' : ''
}

onMounted(load)
</script>

<template>
  <h1>주문 계획 승인</h1>
  <p class="muted">마감 뒤 만든 다음 세션 계획입니다. 승인 마감은 개장 90분 전이며, 승인하지 않은 계획은 실행하지 않습니다.</p>
  <div v-if="error" class="error">{{ error }}</div>
  <div v-if="message" class="success">{{ message }}</div>

  <div class="card">
    <div class="table-wrap">
      <table v-if="plans.length">
        <thead><tr><th>세션</th><th class="num">rev</th><th>상태</th><th>해시</th><th>생성</th><th>승인 마감</th></tr></thead>
        <tbody>
          <tr v-for="p in plans" :key="p.plan_id" class="clickable" :class="{ selected: selected?.plan_id === p.plan_id }" @click="select(p)">
            <td>{{ p.target_session }}</td>
            <td class="num">{{ p.revision }}</td>
            <td><span class="badge" :class="badge(p.status)">{{ p.status }}</span></td>
            <td class="mono">{{ shortHash(p.content_hash) }}</td>
            <td>{{ time(p.created_at) }}</td>
            <td>{{ time(p.expires_at) }}</td>
          </tr>
        </tbody>
      </table>
      <p v-else class="muted">아직 계획이 없습니다.</p>
    </div>
  </div>

  <div v-if="selected" class="card">
    <h2>{{ selected.target_session }} 계획 r{{ selected.revision }} <span class="badge" :class="badge(selected.status)">{{ selected.status }}</span></h2>
    <p>내용 해시 <code>{{ selected.content_hash }}</code></p>
    <p class="muted">승인은 이 해시에 대해서만 유효합니다. 계획이 다시 만들어지면(새 revision) 이 승인은 쓸 수 없습니다.</p>
    <div class="table-wrap">
      <table v-if="items.length">
        <thead>
          <tr><th>#</th><th>종목</th><th>구분</th><th>역할</th><th class="num">수량</th><th class="num">지정가</th><th class="num">stop</th><th class="num">예약 현금</th><th class="num">예약 위험</th><th>근거</th></tr>
        </thead>
        <tbody>
          <tr v-for="it in items" :key="it.item_no">
            <td>{{ it.item_no }}</td>
            <td>{{ it.symbol }}</td>
            <td><span class="badge" :class="it.side === 'BUY' ? 'ok' : 'danger'">{{ it.side }}</span></td>
            <td>{{ it.intent_role }}</td>
            <td class="num">{{ num(it.quantity, 0) }}</td>
            <td class="num">{{ usd(it.limit_price) }}</td>
            <td class="num">{{ usd(it.stop_price) }}</td>
            <td class="num">{{ usd(it.reserved_cash) }}</td>
            <td class="num">{{ usd(it.reserved_risk) }}</td>
            <td class="muted">{{ evidence(it.evidence) }}</td>
          </tr>
        </tbody>
      </table>
      <p v-else class="muted">주문 항목이 없는 계획입니다 (승인해도 주문이 나가지 않습니다).</p>
    </div>
    <p><button @click="showRaw = !showRaw">{{ showRaw ? '원문 숨기기' : '해시 대상 원문 보기' }}</button></p>
    <pre v-if="showRaw" class="mono" style="white-space: pre-wrap; word-break: break-all">{{ selected.content }}</pre>

    <div v-if="canApprove" class="notice">
      <p>승인하려면 인증 앱 코드를 넣으세요. 코드 확인 뒤 5분짜리 1회용 승인 키를 받아 바로 승인합니다.</p>
      <div class="row">
        <TotpInput v-model="code" :disabled="busy" @submit="approve" />
        <button class="primary" :disabled="busy || code.length !== 6" @click="approve">승인</button>
        <button class="danger" :disabled="busy" @click="reject">거절</button>
      </div>
    </div>
    <p v-else-if="selected.status === 'READY' && expired" class="muted">승인 마감이 지났습니다.</p>
  </div>
</template>
