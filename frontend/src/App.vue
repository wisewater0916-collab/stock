<script setup lang="ts">
import { useRouter } from 'vue-router'
import { session, refreshSession } from './session'
import { api } from './api'

const router = useRouter()

async function logout() {
  await api.post('/api/auth/logout')
  await refreshSession()
  router.replace('/login')
}
</script>

<template>
  <nav v-if="session.authenticated" class="top">
    <div class="container">
      <span class="brand">PAPER 운영</span>
      <RouterLink to="/">대시보드</RouterLink>
      <RouterLink to="/plans">주문 계획 승인</RouterLink>
      <RouterLink to="/orders">주문</RouterLink>
      <span class="spacer" />
      <span class="muted">{{ session.username }}</span>
      <button @click="logout">로그아웃</button>
    </div>
  </nav>
  <main class="container">
    <RouterView />
  </main>
</template>
