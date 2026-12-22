<script setup lang="ts">
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { parseSales, reportWorkbook } from './salesReport'

const props = defineProps<{ request: string; answer: string }>()
const { locale } = useI18n()
const zh = computed(() => locale.value.startsWith('zh'))
const report = computed(() => parseSales(props.request))
const busy = ref(false)
const failed = ref(false)
const fmt = (n: number) => n.toLocaleString(locale.value, { maximumFractionDigits: 4 })
const signed = (n: number) => (n > 0 ? '+' : '') + fmt(n)
const tone = (n: number) => (n > 0 ? 'positive' : n < 0 ? 'negative' : '')
const ranked = computed(() =>
  [...(report.value?.channels ?? [])].sort((a, b) => Math.abs(b.change) - Math.abs(a.change)),
)
const peak = computed(() => Math.abs(ranked.value[0]?.change ?? 0) || 1)
const points = computed(() => {
  const values = report.value?.totals ?? []
  const min = Math.min(...values, 0)
  const max = Math.max(...values, 0)
  return values.map((v, i) => ({
    v,
    x: 12 + (i * 276) / (values.length - 1),
    y: 94 - (78 * (v - min)) / (max - min || 1),
  }))
})
async function download() {
  if (!report.value || busy.value) return
  busy.value = true
  failed.value = false
  try {
    const bytes = await reportWorkbook(report.value, zh.value, props.answer)
    const url = URL.createObjectURL(
      new Blob([bytes], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' }),
    )
    const link = document.createElement('a')
    link.href = url
    link.download = zh.value ? '销售分析报告.xlsx' : 'Sales-report.xlsx'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 30000)
  } catch {
    failed.value = true
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section v-if="report" class="sales-report">
    <header>
      <div>
        <h3>{{ zh ? '销售分析' : 'Sales report' }}</h3>
        <small>{{ report.periods.slice(-2).join(' → ') }} {{ report.unit ? ' · ' + report.unit : '' }}</small>
      </div>
      <button :disabled="busy" @click="download">
        <svg
          width="16"
          height="16"
          viewBox="0 0 16 16"
          fill="none"
          stroke="currentColor"
          stroke-width="1.6"
          aria-hidden="true"
        >
          <path d="M8 1v9m-4-4 4 4 4-4M2 10v4h12v-4" /></svg
        >{{ busy ? '…' : zh ? '下载 Excel' : 'Download Excel' }}
      </button>
    </header>
    <p v-if="failed" role="alert">{{ zh ? '生成失败，请重试。' : 'Download failed. Please retry.' }}</p>
    <div class="metrics">
      <div v-for="i in [2, 1]" :key="i">
        <small>{{ report.periods.at(-i) }} · {{ zh ? '销售额' : 'Sales' }}</small
        ><strong>{{ fmt(report.totals.at(-i)!) }}</strong>
      </div>
      <div>
        <small>{{ zh ? '净变化' : 'Change' }}</small
        ><strong :class="tone(report.change)">{{ signed(report.change) }}</strong>
      </div>
      <div>
        <small>{{ zh ? '增长率' : 'Growth' }}</small
        ><strong :class="report.rate === null ? '' : tone(report.rate)">{{
          report.rate === null ? '—' : signed(Number((report.rate * 100).toFixed(2))) + '%'
        }}</strong>
      </div>
    </div>
    <div class="charts">
      <div>
        <h4>{{ zh ? '渠道贡献' : 'Channel contribution' }}</h4>
        <div class="bars">
          <div v-for="c in ranked" :key="c.name" class="bar">
            <span :title="c.name">{{ c.name }}</span>
            <div class="axis">
              <i
                :class="tone(c.change)"
                :style="{
                  width: (50 * Math.abs(c.change)) / peak + '%',
                  left: c.change < 0 ? 'auto' : '50%',
                  right: c.change < 0 ? '50%' : 'auto',
                }"
              />
            </div>
            <b :class="tone(c.change)">{{ signed(c.change) }}</b>
          </div>
        </div>
      </div>
      <div>
        <h4>{{ zh ? '销售趋势' : 'Sales trend' }}</h4>
        <svg
          viewBox="0 0 300 116"
          class="trend"
          role="img"
          :aria-label="report.periods.map((p, i) => p + ' ' + fmt(report!.totals[i])).join(', ')"
        >
          <path d="M12 16H288M12 55H288M12 94H288" stroke="var(--mc-border)" stroke-dasharray="4 4" />
          <polyline
            :points="points.map((p) => p.x + ',' + p.y).join(' ')"
            fill="none"
            stroke="currentColor"
            stroke-width="2.6"
            stroke-linejoin="round"
          />
          <g v-for="(p, i) in points" :key="i">
            <circle :cx="p.x" :cy="p.y" r="4" fill="currentColor">
              <title>{{ report.periods[i] }} · {{ fmt(p.v) }}</title>
            </circle>
            <text
              v-if="points.length <= 5 || i === 0 || i === points.length - 1"
              :x="p.x"
              :y="p.y - 8"
              :text-anchor="i === 0 ? 'start' : i === points.length - 1 ? 'end' : 'middle'"
              fill="currentColor"
            >
              {{ fmt(p.v) }}
            </text>
          </g>
        </svg>
        <div class="periods">
          <small
            v-for="p in points.length <= 5 ? report.periods : [report.periods[0], report.periods.at(-1)]"
            :key="p"
            >{{ p }}</small
          >
        </div>
      </div>
    </div>
    <small
      >{{
        zh
          ? '按发送的原表计算，渠道贡献为末两期销售额之差。'
          : 'Calculated from submitted data. Contributions compare the last two periods.'
      }}
      {{
        report.rate === null
          ? zh
            ? '基期非正，增长率不适用。'
            : 'Growth unavailable for nonpositive baselines.'
          : ''
      }}</small
    >
  </section>
  <small v-else class="report-note">{{
    zh
      ? '未生成图表。请以“渠道”为首列，后接至少两期销售额，使用纯数字并去除合计行和重复渠道。'
      : 'Charts unavailable. Start with Channel, then at least two numeric periods. Remove totals and duplicate channels.'
  }}</small>
</template>

<style scoped>
.sales-report,
.report-note {
  box-sizing: border-box;
  width: min(820px, 96%);
  margin: 0 auto 18px;
  overflow-wrap: anywhere;
}
.sales-report {
  container-type: inline-size;
  background: var(--mc-bg-elevated);
  border: 1px solid var(--mc-border);
  border-radius: 18px;
  padding: 20px;
  color: var(--mc-text-primary);
  font-variant-numeric: tabular-nums;
  --up: #12826b;
  --down: #c45534;
}
:global(.dark) .sales-report {
  --up: #55d6b5;
  --down: #ffa387;
}
header,
.periods,
button {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
h3,
h4 {
  margin: 0;
  font-weight: 650;
}
h3 {
  font-size: 18px;
}
h4 {
  font-size: 14px;
  margin-bottom: 14px;
}
small,
.report-note {
  font-size: 12px;
  color: var(--mc-text-secondary);
}
button {
  border: 0;
  border-radius: 9px;
  background: #116c59;
  color: white;
  cursor: pointer;
  font-size: 13px;
  padding: 10px 13px;
  flex-shrink: 0;
}
button:hover {
  background: #095544;
}
.metrics,
.charts {
  display: grid;
  gap: 10px;
  margin: 18px 0;
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
.metrics > div {
  padding: 13px;
  background: color-mix(in srgb, var(--mc-text-primary) 4%, transparent);
  border-radius: 10px;
}
strong {
  display: block;
  margin-top: 4px;
  font-size: clamp(18px, 3.3cqw, 25px);
}
.charts {
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 28px;
  border-bottom: 1px solid var(--mc-border);
  padding: 4px 0 18px;
}
.bars {
  max-height: 190px;
  overflow: auto;
}
.bar {
  display: grid;
  grid-template-columns: 24% 1fr minmax(42px, 22%);
  align-items: center;
  gap: 8px;
  min-height: 40px;
  font-size: 13px;
}
.bar b {
  text-align: right;
}
.axis {
  height: 12px;
  position: relative;
  border-radius: 4px;
  background: color-mix(in srgb, var(--mc-text-primary) 5%, transparent);
}
.axis::before {
  content: '';
  position: absolute;
  left: 50%;
  top: -5px;
  bottom: -5px;
  border-left: 1px solid var(--mc-text-secondary);
}
i {
  position: absolute;
  height: 100%;
  background: currentColor;
  border-radius: 3px;
}
.positive,
.trend {
  color: var(--up);
}
.negative {
  color: var(--down);
}
.trend {
  width: 100%;
  display: block;
  font-size: 11px;
  overflow: visible;
}
.periods {
  margin-top: -12px;
  padding: 0 6px;
}
@container (max-width:560px) {
  .metrics {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .charts {
    grid-template-columns: minmax(0, 1fr);
    gap: 20px;
  }
  button {
    padding: 9px;
    font-size: 12px;
  }
}
</style>
