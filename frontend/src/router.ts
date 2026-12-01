import { createRouter, createWebHashHistory } from 'vue-router'
import { refreshSession, session } from './session'
import { setUnauthorizedHandler } from './api'
import SetupView from './views/SetupView.vue'
import LoginView from './views/LoginView.vue'
import DashboardView from './views/DashboardView.vue'
import PlansView from './views/PlansView.vue'
import OrdersView from './views/OrdersView.vue'

export const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/setup', component: SetupView, meta: { public: true } },
    { path: '/login', component: LoginView, meta: { public: true } },
    { path: '/', component: DashboardView },
    { path: '/plans', component: PlansView },
    { path: '/orders', component: OrdersView },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})

router.beforeEach(async (to) => {
  if (!session.loaded || to.meta.public) await refreshSession()
  if (session.setupRequired) return to.path === '/setup' ? true : '/setup'
  if (!session.authenticated) return to.path === '/login' ? true : '/login'
  if (to.meta.public) return '/'
  return true
})

// 세션이 만료되면 (유휴 30분, 절대 12시간, 전체 폐기) 로그인 화면으로
setUnauthorizedHandler(async () => {
  await refreshSession()
  if (!session.authenticated) router.replace('/login')
})
