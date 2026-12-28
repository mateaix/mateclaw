<template>
  <form @submit.prevent="emit('send')">
    <textarea v-model="draft" rows="2" maxlength="16000" :disabled="disabled"
      :placeholder="t(reply ? 'graphRun.reply' : 'graphChat.placeholder')" @keydown.enter.exact="enter" />
    <button type="submit" :disabled="disabled || busy || !draft.trim()" :title="t('graphChat.send')">
      <el-icon><Top /></el-icon>
    </button>
  </form>
</template>
<script setup lang="ts">
import { Top } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
const draft = defineModel<string>({ required:true })
const props = defineProps<{disabled:boolean; busy:boolean; reply:boolean}>()
const emit = defineEmits<{send:[]}>()
const { t } = useI18n()
function enter(event:KeyboardEvent) {
  if (event.isComposing) return
  event.preventDefault()
  if (!props.busy && draft.value.trim()) emit('send')
}
</script>
<style scoped>
form { border:1px solid var(--mc-border); border-radius:18px; background:var(--mc-panel-raised); padding:12px 14px; display:flex; align-items:end; gap:10px; }
form:focus-within { border-color:var(--mc-accent); }
textarea { font-size:14px; line-height:1.6; flex:1; min-width:0; resize:none; background:transparent; outline:none; color:var(--mc-text-primary); }
button { width:34px; height:34px; border-radius:11px; display:grid; place-items:center; background:var(--mc-accent); color:white; cursor:pointer; font-size:18px; }
button:disabled { opacity:.45; cursor:default; }
</style>
