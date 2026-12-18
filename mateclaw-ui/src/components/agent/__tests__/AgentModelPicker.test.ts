import { expect, it } from 'vitest'
import { createApp, h, nextTick, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import AgentModelPicker from '../AgentModelPicker.vue'

it('keeps legacy values until selection, searches qualified IDs and clears the pin', async () => {
  const value = ref('legacy/model')
  const models = Array.from({ length: 6 }, (_, index) => ({
    provider: 'gateway' + index, modelName: 'vendor/model', name: 'Alpha',
  }))
  const host = document.createElement('div')
  document.body.append(host)
  const app = createApp(() => h(AgentModelPicker, {
    models, modelValue: value.value, 'onUpdate:modelValue': (next: string) => { value.value = next },
  }))
  app.use(createI18n({ legacy: false, locale: 'en', messages: {
    en: { common: { search: 'Search' }, agents: { fields: { modelGlobalDefault: 'Default' } } },
  } }))
  app.mount(host)
  try {
    expect(host.textContent).toContain('legacy/model')
    host.querySelector('button')!.click()
    await nextTick()
    const input = document.querySelector<HTMLInputElement>('.model-picker__search-input')!
    input.value = 'GATEWAY3/vendor alpha'
    input.dispatchEvent(new Event('input'))
    await nextTick()
    const results = document.querySelectorAll<HTMLButtonElement>('[role="option"]')
    expect(results).toHaveLength(1)
    expect(value.value).toBe('legacy/model')
    results[0]!.click()
    await nextTick()
    expect(value.value).toBe('@gateway3/vendor/model')
    host.querySelector<HTMLButtonElement>('.agent-model-picker > button')!.click()
    await nextTick()
    expect(value.value).toBe('')
    expect(host.textContent).toContain('Default')
  } finally {
    app.unmount()
    host.remove()
  }
})
