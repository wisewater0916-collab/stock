<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { createChart, LineSeries, type IChartApi, type ISeriesApi } from 'lightweight-charts'
import type { NavRow } from '../api'

const props = defineProps<{ rows: NavRow[] }>()
const el = ref<HTMLDivElement>()
let chart: IChartApi | null = null
let series: ISeriesApi<'Line'> | null = null
let observer: ResizeObserver | null = null

function css(name: string) {
  return getComputedStyle(document.documentElement).getPropertyValue(name).trim()
}

function render() {
  if (!series) return
  const data = [...props.rows]
    .sort((a, b) => a.session_date.localeCompare(b.session_date))
    .map((r) => ({ time: r.session_date, value: Number(r.nav) }))
  series.setData(data)
  chart?.timeScale().fitContent()
}

onMounted(() => {
  if (!el.value) return
  chart = createChart(el.value, {
    height: 220,
    layout: { background: { color: 'transparent' }, textColor: css('--muted') },
    grid: { vertLines: { color: css('--border') }, horzLines: { color: css('--border') } },
    rightPriceScale: { borderColor: css('--border') },
    timeScale: { borderColor: css('--border') },
  })
  series = chart.addSeries(LineSeries, { color: css('--accent'), lineWidth: 2 })
  render()
  observer = new ResizeObserver(() => chart?.applyOptions({ width: el.value?.clientWidth ?? 300 }))
  observer.observe(el.value)
})

watch(() => props.rows, render)

onBeforeUnmount(() => {
  observer?.disconnect()
  chart?.remove()
})
</script>

<template>
  <div ref="el" aria-label="일별 NAV 차트" />
</template>
