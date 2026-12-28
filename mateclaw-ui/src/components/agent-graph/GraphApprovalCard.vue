<template>
  <div class="buttons">
    <el-button type="primary" :disabled="disabled" @click="emit('decide', 'yes')">{{ t('graphRun.approve') }}</el-button>
    <el-button :disabled="disabled" @click="emit('decide', 'no')">{{ t('graphRun.reject') }}</el-button>
  </div>
</template>
<script setup lang="ts">
import { useI18n } from 'vue-i18n'
defineProps<{disabled:boolean}>()
const emit = defineEmits<{decide:[answer:'yes'|'no']}>()
const { t } = useI18n()
</script>
<style scoped>
.buttons { display:flex; align-items:center; }
</style>
