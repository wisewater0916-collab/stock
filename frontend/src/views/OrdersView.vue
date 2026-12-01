<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, type OrderRow } from '../api'
import { num, time, usd } from '../format'

const orders = ref<OrderRow[]>([])
const error = ref('')

async function load() {
  try {
    orders.value = await api.get<OrderRow[]>('/api/paper/orders')
  } catch (e) {
    error.value = (e as Error).message
  }
}

function badge(s: string) {
  if (s === 'FILLED') return 'ok'
  if (s.includes('REJECT') || s.includes('UNKNOWN') || s.includes('VOID')) return 'danger'
  return 'warn'
}

onMounted(load)
</script>

<template>
  <h1>주문</h1>
  <p class="muted">PAPER 브로커 주문 (최근 100건). 실계좌 주문은 이 구성에 없습니다.</p>
  <div v-if="error" class="error">{{ error }}</div>
  <div class="card">
    <div class="table-wrap">
      <table v-if="orders.length">
        <thead>
          <tr><th>세션</th><th>종목</th><th>구분</th><th>역할</th><th>유형</th><th class="num">수량</th><th class="num">지정가</th><th class="num">stop</th><th>상태</th><th class="num">체결</th><th class="num">평균 체결가</th><th>갱신</th></tr>
        </thead>
        <tbody>
          <tr v-for="(o, i) in orders" :key="i">
            <td>{{ o.target_session }}</td>
            <td>{{ o.symbol }}</td>
            <td>{{ o.side }}</td>
            <td>{{ o.intent_role }}</td>
            <td>{{ o.order_type }}</td>
            <td class="num">{{ num(o.quantity, 0) }}</td>
            <td class="num">{{ usd(o.limit_price) }}</td>
            <td class="num">{{ usd(o.stop_price) }}</td>
            <td><span class="badge" :class="badge(o.state)">{{ o.state }}</span></td>
            <td class="num">{{ num(o.cumulative_filled, 0) }}</td>
            <td class="num">{{ usd(o.avg_fill_price) }}</td>
            <td>{{ time(o.updated_at) }}</td>
          </tr>
        </tbody>
      </table>
      <p v-else class="muted">주문이 없습니다.</p>
    </div>
  </div>
</template>
